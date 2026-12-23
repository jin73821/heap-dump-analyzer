package com.heapdump.analyzer.parser.sosreport;

import com.heapdump.analyzer.model.SosReportResult;
import com.heapdump.analyzer.model.SosReportResult.Finding;
import com.heapdump.analyzer.util.SafeArchive;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** sosreport 규칙 — 코드로 만든 가짜 트리를 실제로 풀어 분석한다(해제 → 개요 → 로그 → 규칙 → 원인 연결). */
class SosAnalyzerTest {

    @TempDir Path tmp;
    private int seq;

    private static final SafeArchive.Limits LIM = new SafeArchive.Limits(64L << 20, 10_000, 8L << 20, 98_304, 10_000);

    private SosReportResult analyze(Map<String, String> overrides) throws IOException {
        File a = tmp.resolve("s" + (++seq) + ".tar.gz").toFile();
        Files.write(a.toPath(), SosFixtures.tarOf(overrides).gz());
        File d = tmp.resolve("x" + seq).toFile();
        SafeArchive.Report rep = SafeArchive.extract(a, d, LIM, null);
        return SosAnalyzer.analyze(new SosTree(d), rep, null);
    }

    private static Map<String, String> with(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    private static Set<String> codes(SosReportResult r) {
        return r.getFindings().stream().map(Finding::getCode).collect(Collectors.toSet());
    }

    private static Finding find(SosReportResult r, String code) {
        return r.getFindings().stream().filter(f -> code.equals(f.getCode())).findFirst()
                .orElseThrow(() -> new AssertionError(code + " 없음: " + codes(r)));
    }

    @Test
    @DisplayName("개요 — 호스트·OS·커널·CPU·메모리·파일시스템·프로세스를 원본 그대로 읽는다")
    void overview() throws IOException {
        SosReportResult r = analyze(null);
        SosReportResult.Overview o = r.getOverview();
        assertEquals("web01", o.getHostname());
        assertEquals("web01.example.com", o.getFqdn());
        assertEquals("Red Hat Enterprise Linux release 8.10 (Ootpa)", o.getOsRelease());
        assertEquals("4.18.0-553.el8_10.x86_64", o.getKernel());
        assertEquals(4, o.getCpuCount());
        assertEquals(8_000_000L, o.getMemTotalKb());
        assertEquals(5_000_000L, o.getMemAvailableKb());
        assertEquals(0.30, o.getLoad1(), 1e-9);
        assertEquals(12 * 1440L + 3 * 60 + 4, o.getUptimeMinutes());
        assertEquals("4.7.2", r.getMeta().getSosVersion());
        assertEquals(SosRules.RULESET, r.getMeta().getRuleset());
        assertTrue(r.getFilesystems().stream().anyMatch(f -> "/".equals(f.getMount()) && f.getUsePct() == 40));
        assertTrue(r.getTopProcs().stream().anyMatch(p -> "4242".equals(p.getPid()) && "appuser".equals(p.getUser())));
        assertEquals(2, o.getProcessCount());
    }

    @Test
    @DisplayName("멀쩡한 서버 — 심각한 소견이 없다(오탐 없음)")
    void healthyHasNoSeriousFindings() throws IOException {
        SosReportResult r = analyze(null);
        for (Finding f : r.getFindings()) {
            assertTrue(SosRules.rank(f.getSeverity()) <= SosRules.rank("Low"), "멀쩡한 트리에서 " + f.getCode() + " (" + f.getSeverity() + ")");
        }
        assertTrue(r.getDiagnostics().getRuleFailures().isEmpty(), r.getDiagnostics().getRuleFailures().toString());
    }

    @Test
    @DisplayName("OOM — 횟수·희생 프로세스·근거 줄을 싣고, 메모리 부족과 원인으로 잇는다")
    void oomWithLowMemory() throws IOException {
        SosReportResult r = analyze(with(
                "var/log/messages",
                "Dec  1 09:00:01 web01 kernel: java invoked oom-killer: gfp_mask=0x100cca, order=0\n"
              + "Dec  1 09:00:01 web01 kernel: Out of memory: Killed process 4242 (java) total-vm:6000000kB, anon-rss:1600000kB\n"
              + "Dec  1 09:30:11 web01 kernel: Out of memory: Killed process 5151 (java) total-vm:6000000kB, anon-rss:1600000kB\n",
                "proc/meminfo", "MemTotal:        8000000 kB\nMemFree:          100000 kB\nMemAvailable:     200000 kB\nCached:           50000 kB\n"
              + "SwapTotal:       2000000 kB\nSwapFree:         200000 kB\n"));
        Finding oom = find(r, "OOM_KILLER");
        assertEquals("High", oom.getSeverity());
        assertNotNull(oom.getBasis());
        assertTrue(oom.getBasis().stream().anyMatch(l -> l.contains("Killed process 4242")), oom.getBasis().toString());
        assertEquals("var/log/messages", oom.getSource());
        assertTrue(String.valueOf(oom.getEvidence()).contains("java"), "희생 프로세스: " + oom.getEvidence());
        find(r, "MEM_LOW");
        find(r, "SWAP_HEAVY");
        assertTrue(oom.getRelated().contains("MEM_LOW") && oom.getRelated().contains("SWAP_HEAVY"), String.valueOf(oom.getRelated()));
        assertNotNull(r.getVerdict(), "원인이 이어지면 종합 진단이 나온다");
        assertTrue(r.getVerdict().getCodes().contains("OOM_KILLER"));
        assertEquals("High", r.getKpi().getSeverity());
    }

    @Test
    @DisplayName("저장장치 — IO 오류 → 읽기 전용 전환을 잇고 종합 심각도는 Critical")
    void ioErrorToReadOnly() throws IOException {
        SosReportResult r = analyze(with("var/log/messages",
                "Dec  1 09:00:01 web01 kernel: blk_update_request: I/O error, dev sdb, sector 12345\n"
              + "Dec  1 09:00:02 web01 kernel: EXT4-fs error (device sdb1): ext4_journal_check_start:61: Detected aborted journal\n"
              + "Dec  1 09:00:02 web01 kernel: EXT4-fs (sdb1): Remounting filesystem read-only\n"));
        assertTrue(codes(r).containsAll(List.of("IO_ERROR", "FS_ERROR", "FS_READONLY")), codes(r).toString());
        assertTrue(find(r, "FS_READONLY").getRelated().contains("IO_ERROR"));
        assertEquals("Critical", r.getKpi().getSeverity());
        assertEquals("FS_READONLY", r.getVerdict().getCodes().get(0));
        // 심각한 것부터 정렬
        assertEquals("Critical", r.getFindings().get(0).getSeverity());
    }

    @Test
    @DisplayName("파일시스템 — 가득 찬 마운트만 짚고 tmpfs·여유 있는 것은 두지 않는다")
    void fullFilesystem() throws IOException {
        SosReportResult r = analyze(with("sos_commands/filesys/df_-al_-x_autofs",
                "Filesystem                1K-blocks     Used Available Use% Mounted on\n"
              + "/dev/mapper/rhel-root      52403200 51879168    524032  99% /\n"
              + "/dev/sdb1                 104806400 52403200  52403200  50% /data\n"
              + "tmpfs                       4000000  4000000         0 100% /run/user/0\n"));
        Finding f = find(r, "FS_FULL");
        String all = f.getDetail() + " " + f.getEvidence();
        assertTrue(all.contains("99"), all);
        assertFalse(all.contains("/data"), all);
        assertFalse(all.contains("/run/user/0"), "tmpfs 는 대상이 아니다: " + all);
    }

    @Test
    @DisplayName("부하 — CPU 수 대비로 본다")
    void loadIsRelativeToCpus() throws IOException {
        String up = " 10:15:01 up 12 days,  3:04,  2 users,  load average: 9.50, 8.10, 7.00\n";
        assertTrue(codes(analyze(with("sos_commands/host/uptime", up))).contains("LOAD_HIGH"));
        assertFalse(codes(analyze(with("sos_commands/host/uptime", up,
                "sos_commands/processor/lscpu", "CPU(s):              32\n"))).contains("LOAD_HIGH"), "CPU 32개에서 9.5 는 높지 않다");
    }

    @Test
    @DisplayName("실패한 유닛 — 이름을 싣는다")
    void failedUnits() throws IOException {
        SosReportResult r = analyze(with("sos_commands/systemd/systemctl_list-units_--failed",
                "  UNIT            LOAD   ACTIVE SUB    DESCRIPTION\n● mcelog.service loaded failed failed Machine Check Exception Logging Daemon\n\n1 loaded units listed.\n"));
        assertEquals(List.of("mcelog.service"), r.getFailedUnits());
        assertTrue(find(r, "FAILED_UNITS").getDetail().contains("mcelog.service"));
    }

    @Test
    @DisplayName("흔한 무해 문구는 세지 않는다 — 'I/O error' 가 낱말로 들어간 감사 로그·옵션 설명")
    void needlesDoNotMatchOtherLogs() throws IOException {
        SosReportResult r = analyze(with("var/log/messages",
                "Dec  1 09:00:01 web01 systemd[1]: Started Kernel panic simulation docs viewer.service.\n".replace("Kernel panic", "kernel-panic")
              + "Dec  1 09:00:02 web01 app[1]: softlockup_panic=0 soft_lockup_threshold ok\n"));
        assertFalse(codes(r).contains("KERNEL_PANIC"), codes(r).toString());
        assertFalse(codes(r).contains("SOFT_LOCKUP"), codes(r).toString());
    }

    @Test
    @DisplayName("sos 3.x 경로 — 루트의 바로가기·sos_commands/general 에서도 읽는다")
    void olderLayout() throws IOException {
        SosReportResult r = analyze(with(
                "sos_commands/host/hostname", null, "sos_commands/host/uptime", null, "sos_commands/kernel/uname_-a", null,
                "sos_commands/general/hostname", "db07\n",
                "sos_commands/general/uptime", " 01:00:00 up 3 min,  1 user,  load average: 0.10, 0.05, 0.01\n",
                "uname", "Linux db07 3.10.0-1160.el7.x86_64 #1 SMP Mon Oct 19 16:18:59 UTC 2020 x86_64 x86_64 x86_64 GNU/Linux\n"));
        assertEquals("db07", r.getOverview().getHostname());
        assertEquals("3.10.0-1160.el7.x86_64", r.getOverview().getKernel());
        assertEquals(3L, r.getOverview().getUptimeMinutes());
        assertTrue(codes(r).contains("REBOOT_RECENT"));
    }

    @Test
    @DisplayName("자료가 빠져도 끝까지 간다 — 빠진 것을 진단에 적고 규칙은 실패하지 않는다")
    void survivesMissingFiles() throws IOException {
        SosReportResult r = analyze(with("proc/meminfo", null, "sos_commands/process/ps_auxwww", null,
                "sos_commands/filesys/df_-al_-x_autofs", null, "sos_commands/host/uptime", null, "var/log/messages", null));
        assertTrue(r.getDiagnostics().getRuleFailures().isEmpty(), r.getDiagnostics().getRuleFailures().toString());
        assertTrue(r.getDiagnostics().getMissing().contains("proc/meminfo"), r.getDiagnostics().getMissing().toString());
        assertNull(r.getOverview().getMemTotalKb());
        assertEquals("web01", r.getOverview().getHostname());
    }

    @Test
    @DisplayName("결과 JSON — 저장했다 읽어도 같다")
    void codecRoundTrip() throws IOException {
        SosReportResult r = analyze(with("var/log/messages", "Dec  1 09:00:01 web01 kernel: Out of memory: Killed process 4242 (java)\n"));
        String json = SosResultCodec.toJsonCapped(r);
        SosReportResult back = SosResultCodec.fromJson(json);
        assertEquals(codes(r), codes(back));
        assertEquals(r.getOverview().getHostname(), back.getOverview().getHostname());
        assertEquals(json, SosResultCodec.toJsonCapped(back));
    }

    @Test
    @DisplayName("취소·시간 초과 — 규칙 사이 검사점이 던지는 예외는 삼키지 않는다")
    void checkpointStops() throws IOException {
        File a = tmp.resolve("c.tar").toFile();
        Files.write(a.toPath(), SosFixtures.tarOf(null).tar());
        File d = tmp.resolve("cx").toFile();
        SafeArchive.Report rep = SafeArchive.extract(a, d, LIM, null);
        SosException e = assertThrows(SosException.class,
                () -> SosAnalyzer.analyze(new SosTree(d), rep, () -> { throw new SosException("CANCELLED", "stop"); }));
        assertEquals("CANCELLED", e.code());
    }
}
