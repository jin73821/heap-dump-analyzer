package com.heapdump.analyzer.parser.sosreport;

import com.heapdump.analyzer.model.SosReportResult;
import com.heapdump.analyzer.model.SosReportResult.Finding;
import com.heapdump.analyzer.util.SafeArchive;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * sosreport 규칙 분석(2026-12-23). 구조는 스레드 덤프 분석기를 따른다 — 규칙 하나가 예외를 내도
 * {@code RULE_FAILED} 로 남기고 다음 규칙을 돌리고({@link #runRule}), 문제 규칙이 끝난 뒤 원인을 잇고 종합 진단을 만든다.
 *
 * <p>소견은 <b>자료에 있는 사실만</b> 말한다. 자료가 없으면 소견을 내지 않고 {@code diagnostics.missing} 에 남긴다.
 * 로그 소견은 수집 기간 전체에서 센 것이라 오래된 사건일 수 있으므로 처음·마지막 시각을 근거에 싣는다.
 */
public final class SosAnalyzer {

    private static final Logger logger = LoggerFactory.getLogger(SosAnalyzer.class);
    /** 로그 훑기 총량 상한(문자). */
    public static final long MAX_LOG_CHARS = 1024L * 1024 * 1024;

    private final SosTree t;
    private final SosReportResult r = new SosReportResult();
    private final SosLogScanner.Checkpoint checkpoint;
    private final SosLogScanner logs;
    private final Map<String, Finding> byCode = new LinkedHashMap<>();

    private SosAnalyzer(SosTree tree, SosLogScanner.Checkpoint checkpoint) {
        this.t = tree;
        this.checkpoint = checkpoint;
        this.logs = new SosLogScanner(tree, checkpoint, MAX_LOG_CHARS);
    }

    /** @param extract 해제 보고(없으면 null — 테스트가 디렉토리를 직접 만들 때) */
    public static SosReportResult analyze(SosTree tree, SafeArchive.Report extract, SosLogScanner.Checkpoint checkpoint) {
        SosAnalyzer a = new SosAnalyzer(tree, checkpoint == null ? () -> { } : checkpoint);
        return a.run(extract);
    }

    private SosReportResult run(SafeArchive.Report extract) {
        r.getMeta().setRuleset(SosRules.RULESET);
        if (extract != null) {
            SosReportResult.Diagnostics d = r.getDiagnostics();
            r.getMeta().setRoot(extract.root);
            r.getMeta().setEntries(extract.files + extract.dirs + extract.links);
            r.getMeta().setExtractedBytes(extract.bytes);
            d.setFiles(extract.files);
            d.setDirs(extract.dirs);
            d.setLinks(extract.links);
            d.setSkippedInvalid(extract.skippedInvalid);
            d.setSkippedSpecial(extract.skippedSpecial);
            d.setSkippedLinks(extract.skippedLinks);
            d.setSkippedLarge(extract.skippedLarge);
            d.getLargeNames().addAll(extract.largeNames);
            d.setIndexTruncated(extract.indexTruncated);
        }
        runRule("overview", () -> SosOverviewParser.parse(t, r));
        runRule("logs", () -> { logs.scanAll(); logs.fill(r); });

        runRule("log-findings", this::ruleLogFindings);
        runRule("selinux", this::ruleSelinux);
        runRule("filesystems", this::ruleFilesystems);
        runRule("memory", this::ruleMemory);
        runRule("load", this::ruleLoad);
        runRule("units", this::ruleFailedUnits);
        runRule("taint", this::ruleTaint);
        runRule("time-sync", this::ruleTimeSync);
        runRule("kdump", this::ruleKdump);
        runRule("network", this::ruleNetwork);
        runRule("multipath", this::ruleMultipath);
        runRule("sysctl", this::ruleSysctl);
        runRule("limits", this::ruleLimits);
        runRule("reboot", this::ruleRecentBoot);
        // 원인 연결은 문제 규칙이 모두 끝난 뒤, 수집 안내가 붙기 전에 — 종합 진단에 수집 안내가 섞이지 않게
        runRule("correlate", this::correlate);
        runRule("collect", this::ruleCollect);
        finish();
        return r;
    }

    private void runRule(String name, Runnable body) {
        checkpoint.check();
        try {
            body.run();
        } catch (SosException e) {
            throw e;
        } catch (RuntimeException | StackOverflowError e) {
            r.getDiagnostics().getRuleFailures().add(name + ": " + e.getClass().getSimpleName() + ": " + e.getMessage());
            logger.warn("[SosReport] action=rule-failed rule={} — {}", name, e.toString(), e);
        }
    }

    private Finding add(String code, String severity, String area, String title, String detail, String advice) {
        Finding f = new Finding();
        f.setCode(code);
        f.setSeverity(severity);
        f.setArea(area);
        f.setTitle(title);
        f.setDetail(detail);
        f.setAdvice(advice);
        r.getFindings().add(f);
        byCode.putIfAbsent(code, f);
        return f;
    }

    private static void basis(Finding f, List<String> lines) {
        if (lines == null || lines.isEmpty()) return;
        f.setBasis(new ArrayList<>(lines.subList(0, Math.min(SosLogScanner.MAX_SAMPLES, lines.size()))));
    }

    // ══ 로그 ════════════════════════════════════════════════════

    private void ruleLogFindings() {
        Map<String, SosLogScanner.Stat> best = logs.best();
        for (SosRules.LogSig sig : SosRules.LOG_SIGS) {
            SosLogScanner.Stat s = best.get(sig.code());
            if (s == null || s.count == 0) continue;
            String when = s.first == null ? "" : (s.first.equals(s.last) ? " (" + s.first + ")" : " (" + s.first + " ~ " + s.last + ")");
            String detail = s.source + " 로그에서 " + s.count + "건" + when + ".";
            if (!s.victims.isEmpty()) {
                List<Map.Entry<String, Integer>> v = new ArrayList<>(s.victims.entrySet());
                v.sort((a, b) -> b.getValue() - a.getValue());
                StringBuilder sb = new StringBuilder(" 종료된 프로세스: ");
                for (int i = 0; i < Math.min(5, v.size()); i++) {
                    if (i > 0) sb.append(", ");
                    sb.append(v.get(i).getKey()).append(' ').append(v.get(i).getValue()).append("회");
                }
                detail += sb + ".";
            }
            Finding f = add(sig.code(), sig.severity(), sig.area(), sig.title(), detail, sig.advice());
            f.getEvidence().put("count", s.count);
            f.getEvidence().put("source", s.source);
            if (s.first != null) f.getEvidence().put("first", s.first);
            if (s.last != null) f.getEvidence().put("last", s.last);
            if (!s.victims.isEmpty()) f.getEvidence().put("victims", s.victims);
            f.setSource(s.firstFile);
            basis(f, s.samples);
        }
        if (!logs.unreadable.isEmpty()) r.getDiagnostics().getMissing().add("읽지 못한 로그: " + String.join(", ", logs.unreadable));
    }

    private void ruleSelinux() {
        if (logs.avcDenied < SosRules.AVC_WARN) return;
        List<Map.Entry<String, Integer>> v = new ArrayList<>(logs.avcComm.entrySet());
        v.sort((a, b) -> b.getValue() - a.getValue());
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(5, v.size()); i++) {
            if (i > 0) sb.append(", ");
            sb.append(v.get(i).getKey()).append(' ').append(v.get(i).getValue()).append("건");
        }
        Finding f = add("SELINUX_DENIALS", "Low", SosRules.A_SERVICE, "SELinux 거부(AVC denied)가 많습니다",
                "audit.log 에 거부 " + logs.avcDenied + "건" + (sb.length() > 0 ? " — " + sb : "") + ".",
                "서비스 장애와 같은 시각이면 audit2why 로 원인을 확인하고 컨텍스트(restorecon)나 정책을 고치세요. Permissive 면 실제 차단은 아닙니다.");
        f.getEvidence().put("count", logs.avcDenied);
        f.setSource(logs.avcFile);
        basis(f, logs.avcSamples);
    }

    // ══ 상태 ════════════════════════════════════════════════════

    private void ruleFilesystems() {
        List<String> full = new ArrayList<>(), inode = new ArrayList<>();
        int worst = 0;
        for (SosReportResult.Filesystem fs : r.getFilesystems()) {
            if (fs.getUsePct() != null && fs.getUsePct() >= SosRules.FS_WARN_PCT) {
                full.add(fs.getMount() + " " + fs.getUsePct() + "% (남은 " + human(fs.getAvailKb()) + ", " + fs.getDevice() + ")");
                worst = Math.max(worst, fs.getUsePct());
            }
            if (fs.getInodePct() != null && fs.getInodePct() >= SosRules.INODE_WARN_PCT) {
                inode.add(fs.getMount() + " inode " + fs.getInodePct() + "%");
            }
        }
        if (!full.isEmpty()) {
            Finding f = add("FS_FULL", worst >= SosRules.FS_CRIT_PCT ? "Critical" : "High", SosRules.A_STORAGE,
                    "사용률이 높은 파일시스템이 있습니다", full.size() + "개 파일시스템이 " + SosRules.FS_WARN_PCT + "% 이상입니다.",
                    "로그·덤프·임시 파일을 정리하거나 볼륨을 늘리세요. 루트(/)·/var 가 가득 차면 서비스 기동과 로그 기록이 실패합니다.");
            f.getEvidence().put("worstPct", worst);
            f.setSource(dfFile());
            basis(f, full);
        }
        if (!inode.isEmpty()) {
            Finding f = add("INODE_FULL", "High", SosRules.A_STORAGE, "inode 가 거의 다 찬 파일시스템이 있습니다",
                    inode.size() + "개 파일시스템의 inode 사용률이 " + SosRules.INODE_WARN_PCT + "% 이상입니다.",
                    "용량이 남아도 파일을 만들 수 없게 됩니다. 작은 파일이 쌓이는 디렉토리(세션·캐시·메일 큐)를 찾아 정리하세요.");
            f.setSource(dfFile());
            basis(f, inode);
        }
    }

    private String dfFile() {
        for (String n : t.list("sos_commands/filesys")) if (n.startsWith("df_-al")) return "sos_commands/filesys/" + n;
        return null;
    }

    private void ruleMemory() {
        SosReportResult.Overview o = r.getOverview();
        if (o.getMemTotalKb() != null && o.getMemAvailableKb() != null && o.getMemTotalKb() > 0) {
            double ratio = (double) o.getMemAvailableKb() / o.getMemTotalKb();
            if (ratio < SosRules.MEM_LOW_RATIO) {
                Finding f = add("MEM_LOW", ratio < SosRules.MEM_VERY_LOW_RATIO ? "High" : "Medium", SosRules.A_MEMORY,
                        "가용 메모리가 적습니다",
                        "MemAvailable " + human(o.getMemAvailableKb()) + " / 전체 " + human(o.getMemTotalKb()) + " (" + pct1(ratio) + ").",
                        "메모리를 많이 쓰는 프로세스(개요의 상위 프로세스)를 확인하세요. 수집 시점의 값이라 장애 시각과 다를 수 있습니다.");
                f.getEvidence().put("availableRatio", round3(ratio));
                f.setSource("proc/meminfo");
                basis(f, List.of("MemTotal " + o.getMemTotalKb() + " kB", "MemAvailable " + o.getMemAvailableKb() + " kB"));
            }
        }
        if (o.getSwapTotalKb() != null && o.getSwapFreeKb() != null && o.getSwapTotalKb() > 0) {
            long used = o.getSwapTotalKb() - o.getSwapFreeKb();
            double ratio = (double) used / o.getSwapTotalKb();
            if (ratio >= SosRules.SWAP_HEAVY_RATIO) {
                Finding f = add("SWAP_HEAVY", "Medium", SosRules.A_MEMORY, "스왑을 많이 쓰고 있습니다",
                        "스왑 사용 " + human(used) + " / " + human(o.getSwapTotalKb()) + " (" + pct1(ratio) + ").",
                        "스왑 IO 로 응답이 느려집니다. JVM 힙이 스왑으로 나가면 GC 시간이 크게 늘어납니다 — 물리 메모리 대비 프로세스 합계를 확인하세요.");
                f.getEvidence().put("swapUsedRatio", round3(ratio));
                f.setSource("proc/meminfo");
                basis(f, List.of("SwapTotal " + o.getSwapTotalKb() + " kB", "SwapFree " + o.getSwapFreeKb() + " kB"));
            }
        }
        if ("always".equals(o.getThp())) {
            Finding f = add("THP_ENABLED", "Info", SosRules.A_CONFIG, "Transparent Huge Pages 가 always 입니다",
                    "transparent_hugepage/enabled = [always].",
                    "DB(Oracle·MongoDB·Redis 등)와 일부 JVM 워크로드는 지연 급증을 이유로 never 또는 madvise 를 권장합니다. 제품 가이드를 확인하세요.");
            f.setSource("sys/kernel/mm/transparent_hugepage/enabled");
        }
    }

    private void ruleLoad() {
        SosReportResult.Overview o = r.getOverview();
        if (o.getCpuCount() != null && o.getCpuCount() > 0 && o.getLoad5() != null) {
            double per = o.getLoad5() / o.getCpuCount();
            if (per > 1.0) {
                Finding f = add("LOAD_HIGH", per > 2.0 ? "High" : "Medium", SosRules.A_LOAD, "부하(load average)가 CPU 수보다 높습니다",
                        "5분 평균 " + o.getLoad5() + " / CPU " + o.getCpuCount() + "개 (CPU 당 " + String.format("%.2f", per) + ").",
                        "실행 대기뿐 아니라 IO 대기(D 상태)도 부하에 들어갑니다. CPU 사용 상위 프로세스와 디스크 지연을 함께 보세요. "
                                + "sosreport 수집 자체가 부하를 올리므로 1분 평균만 높으면 무시해도 됩니다.");
                f.getEvidence().put("load5", o.getLoad5());
                f.getEvidence().put("cpus", o.getCpuCount());
                basis(f, List.of(String.valueOf(o.getUptime())));
            }
        }
        if (o.getZombieCount() != null && o.getZombieCount() > 0) {
            int z = o.getZombieCount();
            Finding f = add("ZOMBIES", z >= SosRules.ZOMBIE_WARN ? "Medium" : "Low", SosRules.A_LOAD, "좀비 프로세스가 있습니다",
                    "defunct 프로세스 " + z + "개.",
                    "부모 프로세스가 자식의 종료를 거두지 않고 있습니다. 계속 늘면 PID 가 고갈되니 부모 프로세스를 확인하세요.");
            f.getEvidence().put("count", z);
        }
    }

    private void ruleFailedUnits() {
        if (r.getFailedUnits().isEmpty()) return;
        Finding f = add("FAILED_UNITS", "Medium", SosRules.A_SERVICE, "실패한 systemd 유닛이 있습니다",
                r.getFailedUnits().size() + "개 유닛이 failed 상태입니다: "
                        + String.join(", ", r.getFailedUnits().subList(0, Math.min(5, r.getFailedUnits().size())))
                        + (r.getFailedUnits().size() > 5 ? " 외" : ""),
                "systemctl status / journalctl -u 로 실패 사유를 확인하세요. 원문 탭의 systemctl_status_--all 에 마지막 로그가 있습니다.");
        f.setSource(t.first("sos_commands/systemd/systemctl_list-units_--failed", "sos_commands/systemd/systemctl_list-units"));
        basis(f, r.getFailedUnits());
    }

    private void ruleTaint() {
        String raw = r.getOverview().getTainted();
        if (raw == null || !SosOverviewParser.isNum(raw.trim())) return;
        long v = Long.parseLong(raw.trim());
        if (v == 0) return;
        List<String> flags = new ArrayList<>();
        boolean serious = false;
        for (String[] b : SosRules.TAINT_BITS) {
            int bit = Integer.parseInt(b[0]);
            if ((v & (1L << bit)) != 0) {
                flags.add(b[1]);
                if (bit == 4 || bit == 7 || bit == 14) serious = true;
            }
        }
        Finding f = add("KERNEL_TAINTED", serious ? "High" : "Low", SosRules.A_KERNEL, "커널이 tainted 상태입니다",
                "kernel.tainted = " + v + (flags.isEmpty() ? "" : " — " + String.join(", ", flags)) + ".",
                serious ? "부팅 이후 Oops·Machine Check·락업이 있었습니다. 해당 시각의 커널 로그를 확인하세요."
                        : "서드파티·서명 없는 모듈이 올라와 있습니다. 벤더 지원 범위와 모듈 출처를 확인하세요.");
        f.getEvidence().put("tainted", v);
        f.setSource("proc/sys/kernel/tainted");
        basis(f, flags);
    }

    private void ruleTimeSync() {
        String rel = t.first("sos_commands/chrony/chronyc_tracking", "sos_commands/ntp/ntpstat");
        if (rel == null) return;
        List<String> ls = t.lines(rel, SosTree.SMALL);
        String bad = null;
        for (String l : ls) {
            if (l.contains("Cannot talk to daemon")) bad = "chronyd 가 응답하지 않습니다";
            else if (l.contains("Not synchronised") || l.contains("unsynchronised")) bad = "시각이 동기화되지 않았습니다";
        }
        r.getOverview().setTimeSync(bad == null ? "동기화됨" : bad);
        if (bad == null) return;
        Finding f = add("TIME_UNSYNCED", "Low", SosRules.A_SERVICE, "시각 동기화가 되지 않고 있습니다", bad + ".",
                "서버 간 시각이 어긋나면 로그 대조·인증(Kerberos·토큰)·클러스터가 틀어집니다. chronyd 상태와 NTP 서버 도달을 확인하세요.");
        f.setSource(rel);
        basis(f, ls);
    }

    private void ruleKdump() {
        String cmd = r.getOverview().getCmdline();
        if (cmd == null) return;
        if (cmd.contains("crashkernel=")) return;
        Finding f = add("KDUMP_OFF", "Low", SosRules.A_CONFIG, "kdump 용 메모리(crashkernel)가 예약돼 있지 않습니다",
                "커널 명령줄에 crashkernel= 이 없습니다.",
                "커널 패닉 때 vmcore 가 남지 않아 원인 분석이 어렵습니다. crashkernel 을 설정하고 kdump 서비스를 켜세요.");
        f.setSource("proc/cmdline");
    }

    private void ruleNetwork() {
        List<String> errs = new ArrayList<>();
        long worst = 0;
        for (SosReportResult.Nic n : r.getNics()) {
            long e = n.getRxErrors() + n.getTxErrors();
            if (e > 0) {
                errs.add(n.getName() + " — RX errors " + n.getRxErrors() + ", TX errors " + n.getTxErrors()
                        + ", dropped " + (n.getRxDropped() + n.getTxDropped()));
                worst = Math.max(worst, e);
            }
        }
        if (!errs.isEmpty()) {
            Finding f = add("NIC_ERRORS", worst >= SosRules.NIC_ERR_WARN ? "Medium" : "Low", SosRules.A_NETWORK, "오류가 누적된 NIC 가 있습니다",
                    errs.size() + "개 인터페이스에 송수신 오류가 있습니다(부팅 이후 누적).",
                    "케이블·포트·속도 협상(duplex)과 드라이버를 확인하세요. ethtool -S 의 세부 카운터가 원문 탭에 있습니다.");
            f.setSource(t.first("sos_commands/networking/ip_-s_-d_link", "sos_commands/networking/ip_-s_link"));
            basis(f, errs);
        }
        List<String> down = new ArrayList<>();
        String src = null;
        for (String n : t.list("proc/net/bonding")) {
            String rel = "proc/net/bonding/" + n;
            String slave = null;
            for (String l : t.lines(rel, SosTree.SMALL)) {
                if (l.startsWith("Slave Interface:")) slave = l.substring(16).trim();
                else if (slave != null && l.startsWith("MII Status:") && !l.contains("up")) {
                    down.add(n + " / " + slave + " — " + l.trim());
                    if (src == null) src = rel;
                }
            }
        }
        if (!down.isEmpty()) {
            Finding f = add("BOND_DEGRADED", "High", SosRules.A_NETWORK, "본딩 슬레이브가 내려가 있습니다",
                    down.size() + "개 슬레이브의 MII 상태가 up 이 아닙니다.",
                    "이중화가 깨진 상태입니다. 남은 슬레이브가 내려가면 통신이 끊깁니다 — 해당 포트·케이블을 복구하세요.");
            f.setSource(src);
            basis(f, down);
        }
    }

    private void ruleMultipath() {
        String rel = t.first("sos_commands/multipath/multipath_-ll", "sos_commands/multipath/multipath_-l");
        if (rel == null) return;
        List<String> bad = new ArrayList<>();
        for (String l : t.lines(rel, SosTree.MEDIUM)) {
            if (l.contains(" failed ") || l.contains(" faulty ") || l.contains("failed faulty")) bad.add(l.trim());
        }
        if (bad.isEmpty()) return;
        Finding f = add("MULTIPATH_DEGRADED", "High", SosRules.A_STORAGE, "실패한 멀티패스 경로가 있습니다",
                "multipath -ll 에 failed/faulty 경로 " + bad.size() + "개.",
                "스토리지 경로 이중화가 줄었습니다. HBA·스위치·스토리지 포트를 확인하고 경로를 복구하세요.");
        f.getEvidence().put("count", bad.size());
        f.setSource(rel);
        basis(f, bad);
    }

    private void ruleSysctl() {
        String rel = t.first("sos_commands/kernel/sysctl_-a");
        if (rel == null) return;
        Map<String, String> s = new LinkedHashMap<>();
        for (String l : t.lines(rel, SosTree.MEDIUM)) {
            int i = l.indexOf(" = ");
            if (i > 0) s.put(l.substring(0, i).trim(), l.substring(i + 3).trim());
        }
        String fileNr = s.get("fs.file-nr");
        if (fileNr != null) {
            String[] p = fileNr.split("\\s+");
            if (p.length == 3 && SosOverviewParser.isNum(p[0]) && SosOverviewParser.isNum(p[2]) && Long.parseLong(p[2]) > 0) {
                double ratio = (double) Long.parseLong(p[0]) / Long.parseLong(p[2]);
                if (ratio >= SosRules.FD_USE_RATIO) {
                    Finding f = add("FD_NEAR_LIMIT", "High", SosRules.A_CONFIG, "시스템 전체 파일 핸들이 한도에 가깝습니다",
                            "fs.file-nr 사용 " + p[0] + " / 최대 " + p[2] + " (" + pct1(ratio) + ").",
                            "한도에 닿으면 모든 프로세스가 파일·소켓을 열지 못합니다. 누수 프로세스를 찾고 fs.file-max 를 검토하세요.");
                    f.setSource(rel);
                    basis(f, List.of("fs.file-nr = " + fileNr));
                }
            }
        }
        String cnt = s.get("net.netfilter.nf_conntrack_count"), max = s.get("net.netfilter.nf_conntrack_max");
        if (SosOverviewParser.isNum(cnt) && SosOverviewParser.isNum(max) && Long.parseLong(max) > 0) {
            double ratio = (double) Long.parseLong(cnt) / Long.parseLong(max);
            if (ratio >= SosRules.CONNTRACK_USE_RATIO) {
                Finding f = add("CONNTRACK_NEAR_LIMIT", "Medium", SosRules.A_NETWORK, "conntrack 테이블이 한도에 가깝습니다",
                        "nf_conntrack_count " + cnt + " / max " + max + " (" + pct1(ratio) + ").",
                        "가득 차면 새 연결의 패킷이 버려집니다. nf_conntrack_max 를 올리거나 추적 대상을 줄이세요.");
                f.setSource(rel);
            }
        }
        List<String> notes = new ArrayList<>();
        if ("2".equals(s.get("vm.overcommit_memory"))) notes.add("vm.overcommit_memory = 2 (엄격 모드 — 커밋 한도를 넘는 할당이 실패합니다)");
        if ("1".equals(s.get("vm.panic_on_oom"))) notes.add("vm.panic_on_oom = 1 (OOM 때 프로세스 종료 대신 패닉)");
        String sw = s.get("vm.swappiness");
        if (SosOverviewParser.isNum(sw) && Long.parseLong(sw) > 60) notes.add("vm.swappiness = " + sw + " (기본값 60 보다 높아 스왑을 적극적으로 씁니다)");
        if (!notes.isEmpty()) {
            Finding f = add("SYSCTL_NOTE", "Info", SosRules.A_CONFIG, "눈여겨볼 커널 파라미터가 있습니다",
                    notes.size() + "개 항목이 기본값과 다르게 동작에 영향을 줍니다.",
                    "의도한 설정인지 확인하세요. 장애 양상(할당 실패·패닉·스왑 지연)과 맞으면 원인 후보입니다.");
            f.setSource(rel);
            basis(f, notes);
        }
    }

    private void ruleLimits() {
        List<String> files = new ArrayList<>();
        if (t.isFile("etc/security/limits.conf")) files.add("etc/security/limits.conf");
        for (String n : t.list("etc/security/limits.d")) files.add("etc/security/limits.d/" + n);
        if (files.isEmpty()) return;
        List<String> nofile = new ArrayList<>();
        for (String rel : files) {
            for (String l : t.lines(rel, SosTree.SMALL)) {
                String s = l.trim();
                if (s.isEmpty() || s.startsWith("#")) continue;
                String[] p = s.split("\\s+");
                if (p.length >= 4 && p[2].equals("nofile")) nofile.add(s + "  (" + rel + ")");
            }
        }
        if (!nofile.isEmpty()) return;
        Finding f = add("ULIMIT_DEFAULT", "Info", SosRules.A_CONFIG, "nofile 한도가 설정돼 있지 않습니다",
                "limits.conf · limits.d 에 nofile 항목이 없습니다 — 로그인 세션으로 띄운 프로세스는 기본값(soft 1024)을 씁니다.",
                "WAS·DB 계정은 보통 65536 이상을 씁니다. systemd 유닛으로 띄운 서비스는 LimitNOFILE 을 따르므로 유닛 설정도 확인하세요.");
        f.setSource("etc/security/limits.conf");
    }

    private void ruleRecentBoot() {
        Long up = r.getOverview().getUptimeMinutes();
        if (up == null || up >= SosRules.RECENT_BOOT_MINUTES) return;
        Finding f = add("REBOOT_RECENT", "Info", SosRules.A_COLLECT, "수집 직전에 재기동된 시스템입니다",
                "가동 시간 " + up + "분.",
                "메모리·부하·프로세스 수치는 재기동 뒤 값입니다. 장애 당시 상태는 로그 소견과 이전 부팅 로그(journalctl --boot -1)로 판단하세요.");
        basis(f, List.of(String.valueOf(r.getOverview().getUptime())));
    }

    private void ruleCollect() {
        SosReportResult.Diagnostics d = r.getDiagnostics();
        List<String> notes = new ArrayList<>();
        if (d.getSkippedLarge() > 0) notes.add("크기 상한으로 건너뛴 파일 " + d.getSkippedLarge() + "개: " + String.join(", ", d.getLargeNames()));
        if (d.isLogTruncated()) notes.add("로그 훑기 상한에 닿아 일부 로그는 보지 못했습니다.");
        if (d.getSkippedInvalid() > 0) notes.add("경로가 안전하지 않아 건너뛴 엔트리 " + d.getSkippedInvalid() + "개");
        int timeouts = 0;
        String sosLog = t.first("sos_logs/sos.log");
        if (sosLog != null) {
            for (String l : t.lines(sosLog, SosTree.MEDIUM)) if (l.contains("timed out") || l.contains("Timeout exceeded")) timeouts++;
            if (timeouts > 0) notes.add("sos 수집 중 시간 초과 " + timeouts + "건(sos_logs/sos.log) — 해당 명령 출력이 비어 있을 수 있습니다.");
        }
        if (!d.getMissing().isEmpty()) notes.add("없던 자료: " + String.join(", ", d.getMissing()));
        if (!d.getRuleFailures().isEmpty()) notes.add("실패한 규칙 " + d.getRuleFailures().size() + "개 — 해당 영역 소견이 빠졌을 수 있습니다.");
        if (notes.isEmpty()) return;
        Finding f = add("SOS_INCOMPLETE", "Info", SosRules.A_COLLECT, "일부 자료를 보지 못했습니다",
                "아래 자료는 분석에 들어가지 않았습니다.", "빠진 영역의 소견은 '없음' 이 아니라 '확인 못 함' 입니다.");
        if (timeouts > 0) f.setSource(sosLog);
        basis(f, notes);
    }

    // ══ 원인 연결·종합 진단 ══════════════════════════════════════

    private void correlate() {
        Map<String, Set<String>> rel = new LinkedHashMap<>();
        for (String[] c : SosRules.CAUSES) {
            if (!byCode.containsKey(c[0]) || !byCode.containsKey(c[1])) continue;
            rel.computeIfAbsent(c[0], k -> new LinkedHashSet<>()).add(c[1]);
            rel.computeIfAbsent(c[1], k -> new LinkedHashSet<>()).add(c[0]);
        }
        for (Map.Entry<String, Set<String>> e : rel.entrySet()) byCode.get(e.getKey()).setRelated(new ArrayList<>(e.getValue()));
        // 머리: 원인이 이어진 '결과' 소견 중 가장 심각한 것
        Finding head = null;
        List<String> causes = null;
        for (Finding f : r.getFindings()) {
            List<String> cs = new ArrayList<>();
            for (String[] c : SosRules.CAUSES) if (c[0].equals(f.getCode()) && byCode.containsKey(c[1])) cs.add(c[1]);
            if (cs.isEmpty()) continue;
            if (head == null || SosRules.rank(f.getSeverity()) > SosRules.rank(head.getSeverity())) { head = f; causes = cs; }
        }
        if (head == null) return;
        SosReportResult.Verdict v = new SosReportResult.Verdict();
        List<String> titles = new ArrayList<>();
        v.getCodes().add(head.getCode());
        v.getPoints().add(head.getTitle() + " — " + head.getDetail());
        for (String c : causes) {
            Finding cf = byCode.get(c);
            titles.add(cf.getTitle());
            v.getCodes().add(c);
            v.getPoints().add("원인 후보: " + cf.getTitle() + " — " + cf.getDetail());
        }
        v.setHeadline(head.getTitle() + " 원인 후보는 다음과 같습니다: " + String.join(" / ", titles));
        r.setVerdict(v);
    }

    private void finish() {
        r.getFindings().sort(Comparator.comparingInt((Finding f) -> -SosRules.rank(f.getSeverity())));
        SosReportResult.Kpi k = r.getKpi();
        int top = 0;
        for (Finding f : r.getFindings()) {
            switch (String.valueOf(f.getSeverity())) {
                case "Critical" -> k.setCritical(k.getCritical() + 1);
                case "High" -> k.setHigh(k.getHigh() + 1);
                case "Medium" -> k.setMedium(k.getMedium() + 1);
                case "Low" -> k.setLow(k.getLow() + 1);
                default -> k.setInfo(k.getInfo() + 1);
            }
            top = Math.max(top, SosRules.rank(f.getSeverity()));
        }
        k.setFindingCount(r.getFindings().size());
        k.setSeverity(switch (top) { case 5 -> "Critical"; case 4 -> "High"; case 3 -> "Medium"; case 2 -> "Low"; default -> "Info"; });
    }

    // ── 표기 ────────────────────────────────────────────────────

    static String human(long kb) {
        if (kb >= 1024L * 1024 * 1024) return String.format("%.1f TiB", kb / (1024.0 * 1024 * 1024));
        if (kb >= 1024L * 1024) return String.format("%.1f GiB", kb / (1024.0 * 1024));
        if (kb >= 1024) return String.format("%.0f MiB", kb / 1024.0);
        return kb + " KiB";
    }

    private static String pct1(double ratio) { return String.format("%.1f%%", ratio * 100); }

    private static double round3(double v) { return Math.round(v * 1000) / 1000.0; }
}
