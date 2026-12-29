package com.heapdump.analyzer.service;

import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.model.entity.SosReportAnalysisEntity;
import com.heapdump.analyzer.model.entity.TargetServer;
import com.heapdump.analyzer.parser.sosreport.SosFixtures;
import com.heapdump.analyzer.repository.AnalysisHistoryRepository;
import com.heapdump.analyzer.repository.DumpTransferLogRepository;
import com.heapdump.analyzer.repository.TargetServerRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 원격 sosreport 가져오기 (2026-12-23).
 *
 * <p>{@code RemoteDumpService} 는 모르는 종류를 힙 저장소로 보낸다 — 종류별 분기(스캔 경로·저장 위치·경로 검증·이름 점유·자동 전송)에서
 * 하나라도 빠지면 sosreport 가 힙 덤프 목록에 섞인다. 분기를 하나씩 확인한다.
 */
class RemoteDumpSosReportTest {

    @TempDir Path tmp;
    private HeapDumpConfig config;
    private TargetServerRepository serverRepo;
    private SosReportAnalyzerService sos;
    private RemoteDumpService svc;

    @BeforeEach
    void setUp() {
        config = Mockito.mock(HeapDumpConfig.class);
        Mockito.when(config.getDumpFilesDirectory()).thenReturn(tmp.resolve("heap").toString());
        Mockito.when(config.getCoreDumpDirectory()).thenReturn(tmp.resolve("core").toString());
        Mockito.when(config.getGcLogDumpFilesDirectory()).thenReturn(tmp.resolve("gc").toString());
        Mockito.when(config.getSosReportDumpFilesDirectory()).thenReturn(tmp.resolve("sos").toString());
        serverRepo = Mockito.mock(TargetServerRepository.class);
        sos = Mockito.mock(SosReportAnalyzerService.class);
        Mockito.when(sos.maxFileBytes()).thenReturn(1024L * 1024);
        svc = new RemoteDumpService(serverRepo, Mockito.mock(DumpTransferLogRepository.class),
                Mockito.mock(AnalysisHistoryRepository.class), config);
        svc.setSosReportAnalyzerService(sos);
    }

    private static TargetServer server(boolean scanSos) {
        TargetServer s = new TargetServer();
        s.setHost("10.0.0.5");
        s.setPort(22);
        s.setSshUser("sscuser");
        s.setDumpPath("/opt/dumps");
        s.setScanGcLog(true);
        s.setGcLogPath("/logs/was1");
        s.setScanSosReport(scanSos);
        s.setSosReportPath("/var/tmp\n/data/sos");
        return s;
    }

    @Test
    @DisplayName("스캔 경로 — 네 번째 목록이 sosreport. 서버 설정에서 켠 경우에만, 선택하면 그것만")
    void scanPaths() {
        assertEquals(List.of("heap", "core", "gclog", "sosreport"), RemoteDumpService.SCAN_TYPES);
        List<List<String>> all = RemoteDumpService.resolveScanPaths(server(true), null);
        assertEquals(4, all.size());
        assertEquals(List.of("/var/tmp", "/data/sos"), all.get(3));
        assertTrue(RemoteDumpService.resolveScanPaths(server(false), null).get(3).isEmpty(), "설정에서 끄면 스캔하지 않는다");
        assertTrue(RemoteDumpService.resolveScanPaths(server(false), Set.of("sosreport")).get(3).isEmpty(), "꺼진 대상은 선택해도 스캔하지 않는다");
        List<List<String>> only = RemoteDumpService.resolveScanPaths(server(true), Set.of("sosreport"));
        assertTrue(only.get(0).isEmpty() && only.get(1).isEmpty() && only.get(2).isEmpty());
        assertEquals(2, only.get(3).size());
        assertTrue(RemoteDumpService.resolveScanPaths(server(true), Set.of("heap")).get(3).isEmpty());
    }

    @Test
    @DisplayName("저장 위치 — sosreport 는 sosreport 저장소로. 힙 저장소가 아니다")
    void localDir() {
        assertEquals(tmp.resolve("sos").toFile(), svc.localDirFor("sosreport"));
        assertEquals(tmp.resolve("heap").toFile(), svc.localDirFor("heap"));
        assertEquals(tmp.resolve("gc").toFile(), svc.localDirFor("gclog"));
        assertNotEquals(svc.localDirFor("heap"), svc.localDirFor("sosreport"));
    }

    @Test
    @DisplayName("경로 검증 — sosreport 전송은 sosreport 경로 하위만. 힙·GC 경로의 파일을 sosreport 로 받을 수 없고 그 반대도 안 된다")
    void underConfiguredPaths() {
        TargetServer s = server(true);
        assertTrue(RemoteDumpService.isUnderConfiguredPaths(s, "/var/tmp/sosreport-a.tar.xz", "sosreport"));
        assertTrue(RemoteDumpService.isUnderConfiguredPaths(s, "/data/sos/sosreport-a.tar.xz", "sosreport"));
        assertFalse(RemoteDumpService.isUnderConfiguredPaths(s, "/opt/dumps/a.hprof", "sosreport"));
        assertFalse(RemoteDumpService.isUnderConfiguredPaths(s, "/etc/shadow", "sosreport"));
        assertFalse(RemoteDumpService.isUnderConfiguredPaths(s, "/var/tmpx/sosreport-a.tar.xz", "sosreport"), "접두사가 같은 다른 디렉토리");
        assertFalse(RemoteDumpService.isUnderConfiguredPaths(s, "/var/tmp/sosreport-a.tar.xz", "heap"));
        assertFalse(RemoteDumpService.isUnderConfiguredPaths(s, "/var/tmp/sosreport-a.tar.xz", "gclog"));
    }

    @Test
    @DisplayName("이름 점유 — 파일이 없어도 분석 기록이 남은 이름은 회피명으로 받는다(옛 결과가 새 파일에 붙지 않게)")
    void nameTakenByRecord() {
        File dir = svc.localDirFor("sosreport");
        Mockito.when(sos.find("sosreport-a.tar.xz")).thenReturn(Optional.of(new SosReportAnalysisEntity()));
        Mockito.when(sos.find("sosreport-b.tar.xz")).thenReturn(Optional.empty());
        LocalDateTime t = LocalDateTime.of(2026, 12, 23, 15, 30, 45);
        assertEquals("sosreport-a_20261223153045.tar.xz", svc.reserveLocalName(dir, "sosreport-a.tar.xz", svc.nameTaken("sosreport", dir), t));
        assertEquals("sosreport-b.tar.xz", svc.reserveLocalName(dir, "sosreport-b.tar.xz", svc.nameTaken("sosreport", dir), t));
        // 힙의 .gz 짝 규칙을 타지 않는다
        assertFalse(svc.nameTaken("sosreport", dir).test("anything.gz"));
    }

    @Test
    @DisplayName("받은 파일 확인 — sosreport 가 아니거나 상한을 넘으면 사유를 돌려준다(저장소에 넣지 않는다)")
    void rejectReason() throws Exception {
        File ok = tmp.resolve("ok.tar.xz").toFile();
        Files.write(ok.toPath(), SosFixtures.tarOf(null).xz());
        Mockito.when(sos.looksLikeSosReport(ok)).thenReturn(true);
        assertNull(svc.sosReportRejectReason(ok));

        File notSos = tmp.resolve("x.tar.xz").toFile();
        Files.writeString(notSos.toPath(), "hello");
        Mockito.when(sos.looksLikeSosReport(notSos)).thenReturn(false);
        assertTrue(svc.sosReportRejectReason(notSos).contains("sosreport 아카이브가 아닙니다"));

        File big = tmp.resolve("big.tar.xz").toFile();
        Files.write(big.toPath(), new byte[2 * 1024 * 1024]);
        assertTrue(svc.sosReportRejectReason(big).contains("상한"));
        Mockito.verify(sos, Mockito.never()).looksLikeSosReport(big);
    }

    @Test
    @DisplayName("find 출력 파싱 — R|/N| 표지로 읽기 권한을 싣고, 모양이 다른 줄은 버린다")
    void parseLine() {
        Map<String, Object> r = svc.parseSosReportLine("R|1766500000.123|2026-12-23 15:30|22548480|/var/tmp/sosreport-web01-2026-12-23-abc.tar.xz");
        assertEquals("sosreport-web01-2026-12-23-abc.tar.xz", r.get("filename"));
        assertEquals(22548480L, r.get("size"));
        assertNull(r.get("readable"));
        Map<String, Object> n = svc.parseSosReportLine("N|1766500000.1|2026-12-23 15:30|10|/var/tmp/sosreport-x.tar.xz\n");
        assertEquals(Boolean.FALSE, n.get("readable"));
        assertNull(svc.parseSosReportLine("1766500000.1|2026-12-23 15:30|10|/var/tmp/sosreport-x.tar.xz"));
        assertNull(svc.parseSosReportLine("R|notanumber|d|10|/p"));
        assertNull(svc.parseSosReportLine(""));
        assertNull(svc.parseSosReportLine(null));
    }

    // ── 원격 명령 ────────────────────────────────────────────────

    private static List<String> sshArgv(String cmd) throws Exception {
        Process p = new ProcessBuilder("bash", "-c", "ssh(){ printf '%s\\0' \"$@\"; }; " + cmd).redirectErrorStream(true).start();
        byte[] out = p.getInputStream().readAllBytes();
        p.waitFor();
        assertEquals(0, p.exitValue(), "로컬 셸 실행 실패: " + cmd);
        List<String> args = new ArrayList<>();
        for (String a : new String(out, StandardCharsets.UTF_8).split("\0", -1)) args.add(a);
        if (!args.isEmpty() && args.get(args.size() - 1).isEmpty()) args.remove(args.size() - 1);
        return args;
    }

    @Test
    @DisplayName("find 명령 — 경로는 작은따옴표로 감싸이고, 경로에 든 $(…)·따옴표가 로컬에서도 원격에서도 실행되지 않는다")
    void findCommandIsQuoted() throws Exception {
        assumeTrue(new File("/bin/bash").canExecute(), "bash 없음");
        File marker = tmp.resolve("PWNED").toFile();
        String evil = "/var/tmp/x'; touch " + marker + "; echo '$(touch " + marker + ")`touch " + marker + "`";
        String remote = RemoteDumpService.sosReportFindCommand(evil);
        // ① 로컬 셸 층: ssh 가 받는 마지막 인자가 원격 명령 그대로다
        List<String> argv = sshArgv(RemoteDumpService.buildSshCommandString(server(true), remote));
        assertEquals(remote, argv.get(argv.size() - 1));
        assertFalse(marker.exists(), "로컬에서 실행됐다");
        // ② 원격 셸 층: 그 명령을 실제 셸로 돌려도 경로는 한 인자다(없는 경로라 exit 2)
        Process p = new ProcessBuilder("bash", "-c", remote).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor();
        assertEquals(2, p.exitValue(), out);
        assertTrue(out.contains("SOS_PATH_NOT_FOUND"), out);
        assertFalse(marker.exists(), "원격 셸에서 실행됐다");
    }

    @Test
    @DisplayName("find 명령 — 실제로 돌리면 바로 아래의 sosreport 아카이브만 나온다(체크섬·다른 tar·하위 디렉토리 제외)")
    void findCommandSelectsOnlySosReports() throws Exception {
        assumeTrue(new File("/bin/bash").canExecute() && new File("/usr/bin/find").canExecute(), "bash/find 없음");
        Path d = Files.createDirectories(tmp.resolve("var tmp"));   // 공백이 든 경로
        for (String n : new String[]{"sosreport-web01-2026-12-23-abc.tar.xz", "sosreport-web01-2026-12-23-abc.tar.xz.sha256",
                "sosreport-db07-2026-12-20-zzz.tar.gz", "backup.tar.xz", "sosreport-notes.txt"}) {
            Files.writeString(d.resolve(n), "x");
        }
        Files.createDirectories(d.resolve("old"));
        Files.writeString(d.resolve("old/sosreport-old-2026-01-01-aaa.tar.xz"), "x");
        Process p = new ProcessBuilder("bash", "-c", RemoteDumpService.sosReportFindCommand(d.toString())).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor();
        assertEquals(0, p.exitValue());
        List<String> names = new ArrayList<>();
        for (String line : out.split("\n")) {
            Map<String, Object> f = svc.parseSosReportLine(line);
            if (f != null) names.add((String) f.get("filename"));
        }
        names.sort(null);
        assertEquals(List.of("sosreport-db07-2026-12-20-zzz.tar.gz", "sosreport-web01-2026-12-23-abc.tar.xz"), names, out);
    }

    // ── 자동 탐지 ────────────────────────────────────────────────

    @Test
    @DisplayName("자동 탐지 — sosreport 는 목록에 보여도 자동으로 가져오지 않는다(힙 덤프는 가져온다)")
    void autoDetectSkipsSosReports() {
        TargetServer s = server(true);
        org.springframework.test.util.ReflectionTestUtils.setField(s, "id", 1L);   // 오류 맵의 키 — null 이면 맵이 거부한다
        Mockito.when(serverRepo.findByAutoDetectTrueAndEnabledTrue()).thenReturn(List.of(s));
        RemoteDumpService spy = Mockito.spy(svc);
        Map<String, Object> scan = new HashMap<>();
        scan.put("files", List.of(file("/var/tmp/sosreport-web01.tar.xz", "sosreport"), file("/opt/dumps/a.hprof", "heap")));
        Mockito.doReturn(scan).when(spy).scanRemoteDumpsWithStatus(s);
        Mockito.doReturn(null).when(spy).transferFile(Mockito.any(), Mockito.anyString(), Mockito.anyString());
        org.springframework.test.util.ReflectionTestUtils.setField(spy, "scanIntervalSec", 0);
        spy.autoDetectAndTransfer();
        Mockito.verify(spy).transferFile(s, "/opt/dumps/a.hprof", "heap");
        Mockito.verify(spy, Mockito.never()).transferFile(Mockito.any(), Mockito.anyString(), Mockito.eq("sosreport"));
    }

    private static Map<String, Object> file(String path, String type) {
        Map<String, Object> m = new HashMap<>();
        m.put("path", path);
        m.put("fileType", type);
        m.put("transferred", false);
        return m;
    }
}
