package com.heapdump.analyzer.service;

import com.heapdump.analyzer.util.PublicErrors;
import com.heapdump.analyzer.util.UniqueNames;
import com.heapdump.analyzer.util.StoreFiles;
import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.model.entity.DumpTransferLog;
import com.heapdump.analyzer.model.entity.TargetServer;
import com.heapdump.analyzer.repository.AnalysisHistoryRepository;
import com.heapdump.analyzer.repository.DumpTransferLogRepository;
import com.heapdump.analyzer.repository.TargetServerRepository;
import com.heapdump.analyzer.util.JvmHeapCapture;
import com.heapdump.analyzer.util.ProcessTrees;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

@Service
public class RemoteDumpService {

    private static final Logger logger = LoggerFactory.getLogger(RemoteDumpService.class);
    private static final int SSH_TIMEOUT_SEC = 30;
    private static final int SCP_TIMEOUT_SEC = 600; // 10분
    /** JVM 힙 설정 수집(ps + /proc 읽기) — 짧은 스크립트라 20초면 충분. 실패해도 전송 결과에는 영향 없음. */
    private static final int JVM_CAPTURE_TIMEOUT_SEC = 20;
    /** 자동 탐지가 파일 여러 개를 직렬 전송할 때 서버당 SSH 를 반복하지 않기 위한 캡처 재사용 창. */
    private static final long JVM_CAPTURE_CACHE_MS = 5 * 60 * 1000L;

    private final TargetServerRepository serverRepository;
    private final DumpTransferLogRepository transferLogRepository;
    private final AnalysisHistoryRepository analysisHistoryRepository;
    private final HeapDumpConfig config;

    // 동적 스캔 주기 (초) — Settings에서 런타임 변경 가능
    private volatile int scanIntervalSec;
    private final AtomicLong lastScanTime = new AtomicLong(0);

    // SSH/SCP 로컬 실행 계정 — Settings에서 런타임 변경 가능
    private volatile String sshLocalUser;

    // SCP 임시 저장 경로 — Settings에서 런타임 변경 가능
    private volatile String scpTempDir;

    // 마지막 자동 스캔 에러 기록 (서버 ID → 에러 메시지)
    private final Map<Long, String> lastAutoScanErrors = new java.util.concurrent.ConcurrentHashMap<>();

    // 서버별 JVM 캡처 캐시 (서버 ID → 최근 캡처). 매칭은 파일마다 다시 하므로 후보 목록만 재사용한다.
    private record CachedJvmCapture(long atMillis, JvmHeapCapture.Capture capture) {}
    private final Map<Long, CachedJvmCapture> jvmCaptureCache = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 전송 중인 로컬 이름 예약(2026-09-14) — 키 {@link #reservationKey}. 이름 검사는 SCP 시작 전에 한 번만 하므로, 같은 이름을 동시에
     * 받는 두 전송(자동 탐지 + 수동, 탭 두 개)이 둘 다 같은 이름을 고르고 마지막 이동에서 먼저 받은 파일을 덮어썼다. 예약은 성공·실패와 무관하게
     * 전송이 끝나면 푼다(그때는 파일이 디스크에 있어 존재 검사가 대신 막는다).
     */
    private final Set<String> reservedLocalNames = new HashSet<>();

    /** 실행 중인 로컬 명령(runuser/bash → ssh·scp·tar) — 앱 종료 때 자손까지 정리한다(보안 조사 S4-006). */
    private final Set<Process> liveProcesses = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** GC 로그 등록·분석 이력(2026-09-14) — 선택 주입(단위 테스트 null 허용). 의존 방향: RemoteDumpService → GcLog 서비스 단방향. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private GcLogAnalyzerService gcLogAnalyzerService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.heapdump.analyzer.repository.GcLogAnalysisRepository gcLogAnalysisRepository;
    /** sosreport 등록(2026-12-23) — 선택 주입(단위 테스트 null 허용). 의존 방향: RemoteDumpService → sosreport 서비스 단방향. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private SosReportAnalyzerService sosReportAnalyzerService;

    void setSosReportAnalyzerService(SosReportAnalyzerService s) { this.sosReportAnalyzerService = s; }

    /**
     * GC 로그 find 이름 글롭 — 정적 상수(테스트가 고정). ⚠ {@code *gc*.log*} 한 방은 {@code logic.log}·{@code magic.log} 를
     * 잡으므로 금지. 회전 접미사({@code gc.log.0}, {@code .current}, {@code .gz})는 각 글롭 끝의 {@code *} 가 받는다.
     * 2026-10-22: 이름 <b>중간</b>에 {@code gc} 토큰이 있는 형태 — {@code gmadm_1_gc_pid9999.log_20260101}
     * ({@code -Xloggc:…/<인스턴스>_gc_pid%p.log} + 날짜 붙여 보관) — 를 {@code *_gc_*.log*}·{@code *-gc-*.log*} 로 잡는다.
     * 앞뒤가 구분자({@code _}/{@code -})인 토큰만 보므로 {@code logic.log}·{@code magic_x.log} 는 여전히 빠진다.
     */
    static final String[] GC_LOG_NAME_GLOBS = {
            "gc.log*", "gc-*.log*", "gc_*.log*", "*-gc.log*", "*_gc.log*", "*.gc.log*", "gclog*", "*.gclog*", "gc*.log*",
            "*_gc_*.log*", "*-gc-*.log*"
    };

    /** 기록 중 판정 — 이 시간 안에 수정된 최신 파일은 JVM 이 쓰는 중으로 본다(자동 전송 제외). */
    static final long GC_LOG_ACTIVE_WINDOW_SEC = 120;

    public RemoteDumpService(TargetServerRepository serverRepository,
                             DumpTransferLogRepository transferLogRepository,
                             AnalysisHistoryRepository analysisHistoryRepository,
                             HeapDumpConfig config) {
        this.serverRepository = serverRepository;
        this.transferLogRepository = transferLogRepository;
        this.analysisHistoryRepository = analysisHistoryRepository;
        this.config = config;
        this.scanIntervalSec = config.getRemoteScanIntervalSec();
        this.sshLocalUser = config.getSshLocalUser();
        String cfgTemp = config.getScpTempDir();
        try {
            this.scpTempDir = normalizeScpTempDir(cfgTemp);
        } catch (IllegalArgumentException e) {
            logger.warn("[RemoteDump] remote.scp.temp-dir 값이 허용 형식이 아님 — /tmp 사용: {}", e.getMessage());
            this.scpTempDir = "/tmp";
        }
    }

    /** 부팅 시 1회 실행 — 레거시 transfer 로그(remote_filename NULL)를 filename으로 보정. */
    /** 전송본을 저장소로 옮기던 중 서버가 꺼져 남은 숨김 파일을 지운다. */
    private void sweepStagedFiles() {
        for (String type : new String[]{"heap", "core", "gclog", SCAN_SOSREPORT}) {
            File dir = localDirFor(type);
            int n = StoreFiles.sweepStaged(dir);
            if (n > 0) logger.info("[RemoteDump] action=sweep-staged dir={} removed={} by=system", dir, n);
        }
    }

    @PostConstruct
    public void backfillRemoteFilenames() {
        sweepStagedFiles();
        try {
            int updated = transferLogRepository.backfillRemoteFilenameFromLocal();
            if (updated > 0) {
                logger.info("[RemoteDump] Backfilled remote_filename for {} legacy transfer log row(s)", updated);
            }
        } catch (Exception e) {
            logger.warn("[RemoteDump] remote_filename backfill 실패 (무시 가능): {}", e.getMessage());
        }
    }

    // ── 스캔 주기 getter/setter ───────────────────────────────

    public int getScanIntervalSec() { return scanIntervalSec; }

    public void setScanIntervalSec(int sec) {
        this.scanIntervalSec = Math.max(10, sec);
        logger.info("[RemoteDump] Scan interval changed to {}s", this.scanIntervalSec);
    }

    public String getSshLocalUser() { return sshLocalUser; }

    public void setSshLocalUser(String user) {
        String trimmed = (user != null) ? user.trim() : "";
        boolean autoFilled = false;
        if (trimmed.isEmpty()) {
            // 빈 칸이면 현재 프로세스를 기동 중인 OS 계정으로 자동 채움
            String currentUser = System.getProperty("user.name", "");
            if (currentUser != null && !currentUser.trim().isEmpty()) {
                trimmed = currentUser.trim();
                autoFilled = true;
            }
        }
        this.sshLocalUser = trimmed;
        if (autoFilled) {
            logger.info("[RemoteDump] SSH local user empty → auto-filled with current process user '{}'", this.sshLocalUser);
        } else {
            logger.info("[RemoteDump] SSH local user changed to '{}'", this.sshLocalUser);
        }
    }

    public String getScpTempDir() { return scpTempDir; }

    /**
     * scp 임시 디렉토리 변경. 값은 {@code runuser -c} 로 넘기는 셸 문자열의 리다이렉트 대상이 되고
     * {@code application.properties} 에 한 줄로 동기화된다 — {@link #normalizeScpTempDir} 를 통과한 값만 받는다(보안 조사 S1-001).
     */
    public void setScpTempDir(String dir) {
        this.scpTempDir = normalizeScpTempDir(dir);
        logger.info("[RemoteDump] SCP temp dir changed to '{}'", this.scpTempDir);
    }

    /** scp 임시 디렉토리 허용 문자 — 절대경로, 셸 메타문자·공백·따옴표·제어문자(줄바꿈) 없음. */
    private static final java.util.regex.Pattern SCP_TEMP_DIR_ALLOWED =
            java.util.regex.Pattern.compile("/[A-Za-z0-9._+/-]{0,254}");

    /**
     * scp 임시 디렉토리 값 검사. 빈 값은 {@code /tmp}. 위반이면 {@link IllegalArgumentException}.
     * 종전엔 {@code trim()} 만 해서 {@code '} 가 든 경로가 {@link #fetchRemoteLibBundle} 의 {@code > '경로'} 를 깨고
     * 셸 명령이 됐고, 줄바꿈은 {@code application.properties} 에 임의 줄을 만들었다(S1-001·S1-009).
     */
    static String normalizeScpTempDir(String dir) {
        String d = dir == null ? "" : dir.trim();
        if (d.isEmpty()) return "/tmp";
        if (!SCP_TEMP_DIR_ALLOWED.matcher(d).matches()) {
            throw new IllegalArgumentException("SCP 임시 디렉토리는 영문·숫자와 . _ + - / 만 쓴 절대경로여야 합니다(최대 255자)");
        }
        for (String seg : d.split("/")) {
            if (seg.equals("..")) throw new IllegalArgumentException("SCP 임시 디렉토리에 상위 디렉토리 참조(..)가 있습니다");
        }
        return d;
    }

    public Map<Long, String> getLastAutoScanErrors() {
        return Collections.unmodifiableMap(lastAutoScanErrors);
    }

    // ── 런타임 설정 영속화 연동 (LlmConfigService/RagConfigService 와 동일 패턴) ──
    // HeapDumpAnalyzerService.persistSettings()/syncApplicationProperties()/loadSettings() 가 위임 호출.

    /** settings.json 에 저장할 원격(SSH/SCP) 설정 수집. */
    public void collectSettings(Map<String, Object> settings) {
        settings.put("sshLocalUser", sshLocalUser);
        settings.put("scpTempDir", scpTempDir);
        settings.put("scanIntervalSec", scanIntervalSec);
    }

    /** application.properties 동기화용 키-값 수집(줄 단위 치환). */
    public void collectApplicationProperties(Map<String, String> updates) {
        updates.put("remote.ssh.local-user", sshLocalUser != null ? sshLocalUser : "");
        updates.put("remote.scp.temp-dir", scpTempDir != null ? scpTempDir : "/tmp");
        updates.put("remote.scan.interval-sec", String.valueOf(scanIntervalSec));
    }

    /** settings.json 복원 — 저장된 값으로 런타임 필드 덮어씀(application.properties 기본값 우선). */
    public void applyFromSettings(Map<String, Object> saved) {
        if (saved.containsKey("sshLocalUser")) {
            Object v = saved.get("sshLocalUser");
            if (v != null) {
                this.sshLocalUser = String.valueOf(v).trim();
                logger.info("[Settings] Restored sshLocalUser='{}'", this.sshLocalUser);
            }
        }
        if (saved.containsKey("scpTempDir")) {
            Object v = saved.get("scpTempDir");
            if (v != null && !String.valueOf(v).trim().isEmpty()) {
                try {
                    this.scpTempDir = normalizeScpTempDir(String.valueOf(v));
                    logger.info("[Settings] Restored scpTempDir='{}'", this.scpTempDir);
                } catch (IllegalArgumentException e) {
                    logger.warn("[Settings] settings.json scpTempDir 값이 허용 형식이 아님 — 기존 값 '{}' 유지: {}", this.scpTempDir, e.getMessage());
                }
            }
        }
        if (saved.containsKey("scanIntervalSec")) {
            Object v = saved.get("scanIntervalSec");
            int sec = (v instanceof Number) ? ((Number) v).intValue() : -1;
            if (sec <= 0 && v != null) {
                try { sec = Integer.parseInt(String.valueOf(v).trim()); }
                catch (NumberFormatException e) { logger.warn("[RemoteDump] settings.json scanIntervalSec 값이 숫자가 아님 — 기존 값 유지: {}", v); }
            }
            if (sec > 0) {
                this.scanIntervalSec = sec;
                logger.info("[Settings] Restored scanIntervalSec={}", this.scanIntervalSec);
            }
        }
    }

    /**
     * SSH 연결 테스트 — 성공/실패 시 서버 상태 DB 업데이트 + 결과 로그.
     * 종전엔 로그가 한 줄도 없었고, 사유를 stderr 에서만 찾아 SFTP 전용 계정처럼 stdout 으로 거절하는 서버는
     * 화면에 "SSH 연결 실패: " 만 남았다(2026-12-10, 함정 98).
     */
    public Map<String, Object> testConnection(TargetServer server) {
        Map<String, Object> result = new HashMap<>();
        String target = server.getSshUser() + "@" + server.getHost() + ":" + server.getPort();
        try {
            String[] cmd = buildSshCommand(server, "echo OK && hostname");
            ProcessResult pr = executeCommand(cmd, SSH_TIMEOUT_SEC);
            if (pr.exitCode == 0 && pr.stdout.contains("OK")) {
                String hostname = pr.stdout.replace("OK", "").trim();
                result.put("success", true);
                result.put("hostname", hostname);
                result.put("message", "연결 성공");
                updateServerStatus(server, "OK", null);
                logger.info("[RemoteDump] Connection test OK on {} ({}) hostname={}", server.getName(), target, hostname);
            } else {
                String code = sshFailureCode(pr.stdout, pr.stderr);
                String reason = sshFailureReason(pr.exitCode, pr.stdout, pr.stderr);
                String errMsg = "SSH 연결 실패: " + reason;
                result.put("success", false);
                result.put("errorCode", code);
                result.put("message", errMsg);
                updateServerStatus(server, "FAIL", errMsg);
                logger.warn("[RemoteDump] Connection test failed on {} ({}): exit={}, code={}, reason={}",
                        server.getName(), target, pr.exitCode, code, reason);
            }
        } catch (Exception e) {
            String errMsg = PublicErrors.text(logger, "SSH 연결 오류", e);
            result.put("success", false);
            result.put("errorCode", "TEST_EXCEPTION");
            result.put("message", errMsg);
            updateServerStatus(server, "FAIL", errMsg);
            logger.warn("[RemoteDump] Connection test error on {} ({}): {}", server.getName(), target, e.toString());
        }
        return result;
    }

    /**
     * 원격 서버에서 힙 덤프 + 코어파일 목록 스캔 — 다중 경로(최대 TargetServer.MAX_DUMP_PATHS=10개) 모두 순회.
     * - 모든 경로가 같은 종류(NOT_FOUND / NOT_READABLE / SSH_ERROR)로 실패하면 그 errorCode 반환
     * - 일부만 실패하면 partial 성공: 성공한 경로의 파일은 반환, 실패 경로는 pathErrors에 기록
     * - 한 경로라도 성공하면 서버 상태는 OK
     */
    public Map<String, Object> scanRemoteDumpsWithStatus(TargetServer server) {
        return scanRemoteDumpsWithStatus(server, null);
    }

    /** 스캔 대상 키 — 화면의 선택지·요청 파라미터 {@code types} 와 같은 이름. */
    public static final String SCAN_HEAP = "heap", SCAN_CORE = "core", SCAN_GCLOG = "gclog", SCAN_SOSREPORT = "sosreport";
    public static final List<String> SCAN_TYPES = List.of(SCAN_HEAP, SCAN_CORE, SCAN_GCLOG, SCAN_SOSREPORT);

    /**
     * 이번 스캔에서 훑을 경로 — {@code [heap, core, gclog, sosreport]} 순서. 서버 설정의 탐지 대상(scanHeap/scanCore/scanGcLog)이 상한이고,
     * {@code types} 가 있으면 그 안에서 더 좁힌다(2026-09-16 스캔 대상 선택). 설정에서 끈 대상은 선택해도 스캔하지 않는다 —
     * 코어·GC 경로는 설정 화면이 대상이 켜져 있을 때만 받으므로 꺼진 대상의 경로는 낡았을 수 있다.
     */
    static List<List<String>> resolveScanPaths(TargetServer server, Set<String> types) {
        boolean all = types == null;
        List<String> heap = server.isScanHeap() && (all || types.contains(SCAN_HEAP)) ? server.getDumpPaths() : Collections.emptyList();
        List<String> core = server.isScanCore() && (all || types.contains(SCAN_CORE)) ? server.getCoreDumpPaths() : Collections.emptyList();
        List<String> gc = server.isScanGcLog() && (all || types.contains(SCAN_GCLOG)) ? server.getGcLogPaths() : Collections.emptyList();
        List<String> sos = server.isScanSosReport() && (all || types.contains(SCAN_SOSREPORT)) ? server.getSosReportPaths() : Collections.emptyList();
        return List.of(heap, core, gc, sos);
    }

    /**
     * @param types 스캔할 대상({@link #SCAN_TYPES} 부분집합). null 이면 서버 설정의 탐지 대상 전부(자동 탐지·종전 호출).
     *              비어 있지 않은데 서버 설정과 겹치는 경로가 없으면 오류로 돌려주되 <b>서버 상태를 FAIL 로 바꾸지 않는다</b> —
     *              사용자의 선택 결과이지 연결 문제가 아니다.
     */
    public Map<String, Object> scanRemoteDumpsWithStatus(TargetServer server, Set<String> types) {
        Map<String, Object> result = new HashMap<>();
        List<Map<String, Object>> files = new ArrayList<>();
        List<Map<String, Object>> pathErrors = new ArrayList<>();

        List<List<String>> resolved = resolveScanPaths(server, types);
        List<String> heapPaths = resolved.get(0);
        List<String> corePaths = resolved.get(1);
        List<String> gcPaths = resolved.get(2);
        List<String> sosPaths = resolved.get(3);

        if (types != null && heapPaths.isEmpty() && corePaths.isEmpty() && gcPaths.isEmpty() && sosPaths.isEmpty()) {
            result.put("errorCode", "NO_SCAN_TARGET");
            result.put("error", "선택한 스캔 대상에 설정된 탐지 경로가 없습니다. 서버 설정의 탐지 대상과 경로를 확인하세요.");
            result.put("files", files);
            result.put("count", 0);
            return result;
        }

        if (heapPaths.isEmpty() && corePaths.isEmpty() && gcPaths.isEmpty() && sosPaths.isEmpty()) {
            String errorMsg = server.isScanHeap() || server.isScanCore() || server.isScanGcLog() || server.isScanSosReport()
                    ? "탐지 경로가 설정되지 않았습니다."
                    : "힙덤프·코어파일·GC 로그·sosreport 탐지 경로가 설정되지 않았습니다.";
            result.put("errorCode", "NO_DUMP_PATH");
            result.put("error", errorMsg);
            result.put("files", files);
            result.put("count", 0);
            updateServerStatus(server, "FAIL", errorMsg);
            return result;
        }

        Set<String> seenPaths = new HashSet<>();
        ScanAccumulator acc = new ScanAccumulator();

        // 힙덤프 경로 스캔
        scanPathList(server, heapPaths, this::scanSinglePath, "스캔 실패: ",
                "[RemoteDump] Scan failed for {} path={}: {}", files, seenPaths, pathErrors, acc);
        // 코어파일 경로 스캔
        scanPathList(server, corePaths, this::scanCorePath, "코어파일 스캔 실패: ",
                "[RemoteDump] Core scan failed for {} path={}: {}", files, seenPaths, pathErrors, acc);
        // GC 로그 경로 스캔 (2026-09-14)
        scanPathList(server, gcPaths, this::scanGcLogPath, "GC 로그 스캔 실패: ",
                "[RemoteDump] GC log scan failed for {} path={}: {}", files, seenPaths, pathErrors, acc);
        // sosreport 경로 스캔 (2026-12-23)
        scanPathList(server, sosPaths, this::scanSosReportPath, "sosreport 스캔 실패: ",
                "[RemoteDump] sosreport scan failed for {} path={}: {}", files, seenPaths, pathErrors, acc);

        int successCount = acc.successCount;
        String firstFatalError = acc.firstFatalError;
        String firstFatalCode = acc.firstFatalCode;

        // 탐지 파일 — 수정시각(mtime) 기준 내림차순 정렬 (최신 파일 우선)
        files.sort((a, b) -> {
            double ma = a.get("mtime") instanceof Number ? ((Number) a.get("mtime")).doubleValue() : 0;
            double mb = b.get("mtime") instanceof Number ? ((Number) b.get("mtime")).doubleValue() : 0;
            return Double.compare(mb, ma);
        });

        result.put("files", files);
        result.put("count", files.size());
        if (!pathErrors.isEmpty()) result.put("pathErrors", pathErrors);

        if (successCount == 0) {
            result.put("errorCode", firstFatalCode != null ? firstFatalCode : "SCAN_EXCEPTION");
            result.put("error", firstFatalError != null ? firstFatalError : "모든 경로 스캔 실패");
            updateServerStatus(server, "FAIL", firstFatalError);
        } else {
            updateServerStatus(server, "OK", null);
        }
        logger.info("[RemoteDump] Scanned {} files ({} heap-paths, {} core-paths, {} gclog-paths, {} sos-paths) on server {} types={}",
                files.size(), heapPaths.size(), corePaths.size(), gcPaths.size(), sosPaths.size(), server.getName(), types == null ? "all" : types);
        return result;
    }

    /** 힙덤프 단일 경로 스캔 — error/errorCode/files 키 반환. 상태 DB 업데이트는 호출자에서 집계. */
    /** 경로 목록 스캔 공통 루프 — 힙/코어 경로 스캔이 완전 동일 구조라 스캐너/문구만 주입. */
    private void scanPathList(TargetServer server, List<String> paths,
                              PathScanner scanner,
                              String failPrefix, String failLogFormat,
                              List<Map<String, Object>> files, Set<String> seenPaths,
                              List<Map<String, Object>> pathErrors, ScanAccumulator acc) {
        for (String dumpPath : paths) {
            // SFTP 전용 계정은 경로와 무관하게 모든 명령이 거절된다 — 남은 경로(최대 30개)마다 접속·경고 로그를 반복하지 않는다
            if (acc.sftpOnly) break;
            try {
                Map<String, Object> single = scanner.scan(server, dumpPath);
                if (single.containsKey("error")) {
                    Map<String, Object> err = new HashMap<>();
                    err.put("dumpPath", dumpPath);
                    err.put("errorCode", single.get("errorCode"));
                    err.put("error", single.get("error"));
                    pathErrors.add(err);
                    if (acc.firstFatalError == null) {
                        acc.firstFatalError = (String) single.get("error");
                        acc.firstFatalCode = (String) single.get("errorCode");
                    }
                    if (ERR_SFTP_ONLY.equals(single.get("errorCode"))) acc.sftpOnly = true;
                } else {
                    acc.successCount++;
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> pathFiles = (List<Map<String, Object>>) single.get("files");
                    for (Map<String, Object> f : pathFiles) {
                        String p = (String) f.get("path");
                        if (p != null && seenPaths.add(p)) {
                            files.add(f);
                        }
                    }
                }
            } catch (Exception e) {
                String scanError = failPrefix + PublicErrors.only(logger, "스캔하지 못했습니다", e);
                Map<String, Object> err = new HashMap<>();
                err.put("dumpPath", dumpPath);
                err.put("errorCode", "SCAN_EXCEPTION");
                err.put("error", scanError);
                pathErrors.add(err);
                if (acc.firstFatalError == null) {
                    acc.firstFatalError = scanError;
                    acc.firstFatalCode = "SCAN_EXCEPTION";
                }
                logger.error(failLogFormat, server.getName(), dumpPath, e.getMessage());
            }
        }
    }

    @FunctionalInterface
    private interface PathScanner {
        Map<String, Object> scan(TargetServer server, String path) throws Exception;
    }

    private static final class ScanAccumulator {
        int successCount;
        String firstFatalError;
        String firstFatalCode;
        /** 한 경로라도 {@link #ERR_SFTP_ONLY} 로 거절되면 true — 이후 경로는 건너뛴다. */
        boolean sftpOnly;
    }

    private Map<String, Object> scanSinglePath(TargetServer server, String dumpPath) throws Exception {
        Map<String, Object> result = new HashMap<>();
        List<Map<String, Object>> files = new ArrayList<>();

        // 경로 존재/권한 체크를 find 앞에 두어 exit 2/3으로 명확히 구분.
        // find 끝의 `|| true` : 하위 디렉토리 권한 부족 등으로 find 가 exit 1 로 끝나도
        //   매칭된 파일이 stdout 에 있으면 성공으로 처리. find stderr 는 그대로 SSH stderr 로
        //   올라와 디버깅 단서로 로그에 남김 (2>/dev/null 로 묻히지 않음).
        String safePath = dumpPath.replace("'", "'\\''");
        // -printf 로 epoch mtime(%T@) + 정렬가능 날짜 + 크기 + 경로를 '|' 구분 출력.
        //   기존 `-exec ls -la` 의 파일별 fork 제거 + 정렬 키(mtime) 확보. (String.format 미사용:
        //   printf 포맷의 % 가 format specifier 로 오인되는 것 방지 — 경로만 직접 치환.)
        String findCmd =
            "[ -d '" + safePath + "' ] || { echo HEAPDUMP_PATH_NOT_FOUND >&2; exit 2; }; "
            + "[ -r '" + safePath + "' ] || { echo HEAPDUMP_PATH_NOT_READABLE >&2; exit 3; }; "
            + "find '" + safePath + "' -maxdepth 2 -type f \\( -name '*.hprof' -o -name '*.hprof.gz' -o -name '*.bin' -o -name '*.dump' -o -name '*.dmp' -o -name '*.gz' \\) "
            // GC 로그 압축본(gc.log.gz)이 힙 경로 밑에 있으면 '*.gz' 에 걸려 힙으로 분류된다 — 힙덤프가 .log.gz 로 끝날 일은 없다(2026-09-14)
            + "! -name '*.log.gz' "
            + "-printf '%T@|%TY-%Tm-%Td %TH:%TM|%s|%p\\n' || true";
        String[] cmd = buildSshCommand(server, findCmd);
        ProcessResult pr = executeCommand(cmd, SSH_TIMEOUT_SEC);

        if (pr.exitCode == 2) {
            result.put("errorCode", "DUMP_PATH_NOT_FOUND");
            result.put("error", "원격 덤프 경로가 존재하지 않습니다: " + dumpPath);
            logger.warn("[RemoteDump] Dump path not found on {}: {}", server.getName(), dumpPath);
        } else if (pr.exitCode == 3) {
            result.put("errorCode", "DUMP_PATH_NOT_READABLE");
            result.put("error", "원격 덤프 경로 읽기 권한이 없습니다: " + dumpPath);
            logger.warn("[RemoteDump] Dump path not readable on {} (user={}): {}",
                    server.getName(), server.getSshUser(), dumpPath);
        } else if (pr.exitCode != 0) {
            String errorMsg = sshFailureReason(pr.exitCode, pr.stdout, pr.stderr);
            result.put("errorCode", sshFailureCode(pr.stdout, pr.stderr));
            result.put("error", "SSH 오류: " + errorMsg);
            logger.warn("[RemoteDump] SSH error on {} path={}: exit={}, reason={}",
                    server.getName(), dumpPath, pr.exitCode, errorMsg);
        } else {
            String nonFatal = stripBanners(pr.stderr, 5);
            if (!nonFatal.isEmpty()) {
                logger.info("[RemoteDump] find non-fatal stderr on {} path={}: {}",
                        server.getName(), dumpPath, nonFatal);
            }
            if (!pr.stdout.trim().isEmpty()) {
                for (String line : pr.stdout.split("\n")) {
                    line = line.trim();
                    if (line.isEmpty()) continue;
                    Map<String, Object> fileInfo = parsePrintfLine(line);
                    if (fileInfo != null) {
                        String filename = (String) fileInfo.get("filename");
                        Long size = (Long) fileInfo.get("size");
                        File localDir = new File(config.getDumpFilesDirectory());
                        String matchedLocalFilename = findTransferredLocal(server, filename, (String) fileInfo.get("path"), size,
                                local -> new File(localDir, local).exists() || new File(localDir, local + ".gz").exists());
                        boolean transferred = matchedLocalFilename != null;
                        boolean analyzed = transferred
                                && analysisHistoryRepository.existsByFilename(matchedLocalFilename);
                        fileInfo.put("transferred", transferred);
                        fileInfo.put("analyzed", analyzed);
                        // 로컬 파일명 — 원격 원본명과 다를 수 있다(중복명 전송). 스캔 패널의 '분석 시작'이 이 이름으로 이동한다.
                        if (matchedLocalFilename != null) fileInfo.put("localFilename", matchedLocalFilename);
                        fileInfo.put("sourceDumpPath", dumpPath);
                        fileInfo.put("fileType", "heap");
                        files.add(fileInfo);
                    }
                }
            }
        }
        result.put("files", files);
        return result;
    }

    /**
     * GC 로그 단일 경로 스캔 (2026-09-14) — {@link #GC_LOG_NAME_GLOBS} 이름 패턴, {@code -maxdepth 2}.
     * transferred 판정은 GC 로그 디렉토리, analyzed 는 {@code gc_log_analysis} SUCCESS. 디렉토리 내 최신 파일이
     * {@link #GC_LOG_ACTIVE_WINDOW_SEC} 안에 수정됐거나 이름이 {@code .current} 로 끝나면 {@code active=true}(기록 중 — 자동 전송 제외).
     */
    /**
     * 스캔 행의 '분석 완료' 판정 — 분석된 행의 이름을 돌려준다(아니면 null). 자기 결과가 SUCCESS 면 자기 이름,
     * <b>이어 붙인 묶음의 구성 파일이면 대표가 SUCCESS 일 때 대표 이름</b>이다(2026-09-23). 구성 파일 행은 늘 미분석
     * 상태라 자기 상태만 보면, 회전본 6개를 묶어 분석한 뒤에도 나머지 5개에 '분석 시작' 이 계속 붙는다.
     */
    static String gcLogAnalyzedVia(com.heapdump.analyzer.repository.GcLogAnalysisRepository repo, String localFilename) {
        if (repo == null || localFilename == null) return null;
        com.heapdump.analyzer.model.entity.GcLogAnalysisEntity e = repo.findByFilename(localFilename).orElse(null);
        if (e == null) return null;
        if (com.heapdump.analyzer.model.entity.GcLogAnalysisEntity.STATUS_SUCCESS.equals(e.getStatus())) return localFilename;
        if (e.getPartOf() == null) return null;
        return repo.findByFilename(e.getPartOf())
                .filter(r -> com.heapdump.analyzer.model.entity.GcLogAnalysisEntity.STATUS_SUCCESS.equals(r.getStatus()))
                .map(com.heapdump.analyzer.model.entity.GcLogAnalysisEntity::getFilename)
                .orElse(null);
    }

    private Map<String, Object> scanGcLogPath(TargetServer server, String gcPath) throws Exception {
        Map<String, Object> result = new HashMap<>();
        List<Map<String, Object>> files = new ArrayList<>();
        String safePath = gcPath.replace("'", "'\\''");
        StringBuilder names = new StringBuilder();
        for (int i = 0; i < GC_LOG_NAME_GLOBS.length; i++) {
            if (i > 0) names.append(" -o ");
            names.append("-name '").append(GC_LOG_NAME_GLOBS[i]).append('\'');
        }
        String findCmd =
            "[ -d '" + safePath + "' ] || { echo GCLOG_PATH_NOT_FOUND >&2; exit 2; }; "
            + "[ -r '" + safePath + "' ] || { echo GCLOG_PATH_NOT_READABLE >&2; exit 3; }; "
            + "find '" + safePath + "' -maxdepth 2 -type f \\( " + names + " \\) "
            + "-printf '%T@|%TY-%Tm-%Td %TH:%TM|%s|%p\\n' || true";
        String[] cmd = buildSshCommand(server, findCmd);
        ProcessResult pr = executeCommand(cmd, SSH_TIMEOUT_SEC);

        if (pr.exitCode == 2) {
            result.put("errorCode", "DUMP_PATH_NOT_FOUND");
            result.put("error", "원격 GC 로그 경로가 존재하지 않습니다: " + gcPath);
            logger.warn("[RemoteDump] GC log path not found on {}: {}", server.getName(), gcPath);
        } else if (pr.exitCode == 3) {
            result.put("errorCode", "DUMP_PATH_NOT_READABLE");
            result.put("error", "원격 GC 로그 경로 읽기 권한이 없습니다: " + gcPath);
            logger.warn("[RemoteDump] GC log path not readable on {} (user={}): {}", server.getName(), server.getSshUser(), gcPath);
        } else if (pr.exitCode != 0) {
            String errorMsg = sshFailureReason(pr.exitCode, pr.stdout, pr.stderr);
            result.put("errorCode", sshFailureCode(pr.stdout, pr.stderr));
            result.put("error", "SSH 오류: " + errorMsg);
            logger.warn("[RemoteDump] SSH error on {} gclog path={}: exit={}, reason={}", server.getName(), gcPath, pr.exitCode, errorMsg);
        } else {
            String nonFatal = stripBanners(pr.stderr, 5);
            if (!nonFatal.isEmpty()) logger.info("[RemoteDump] find non-fatal stderr on {} gclog path={}: {}", server.getName(), gcPath, nonFatal);
            File localDir = new File(config.getGcLogDumpFilesDirectory());
            double newestMtime = -1;
            for (String line : pr.stdout.split("\n")) {
                line = line.trim();
                if (line.isEmpty()) continue;
                Map<String, Object> fileInfo = parsePrintfLine(line);
                if (fileInfo == null) continue;
                String filename = (String) fileInfo.get("filename");
                Long size = (Long) fileInfo.get("size");
                double mtime = fileInfo.get("mtime") instanceof Number ? ((Number) fileInfo.get("mtime")).doubleValue() : 0;
                if (mtime > newestMtime) newestMtime = mtime;
                String matchedLocalFilename = findTransferredLocal(server, filename, (String) fileInfo.get("path"), size,
                        local -> new File(localDir, local).exists());
                boolean transferred = matchedLocalFilename != null;
                String analyzedVia = transferred ? gcLogAnalyzedVia(gcLogAnalysisRepository, matchedLocalFilename) : null;
                fileInfo.put("transferred", transferred);
                fileInfo.put("analyzed", analyzedVia != null);
                if (analyzedVia != null && !analyzedVia.equals(matchedLocalFilename)) fileInfo.put("groupRep", analyzedVia);
                if (matchedLocalFilename != null) fileInfo.put("localFilename", matchedLocalFilename);
                fileInfo.put("sourceDumpPath", gcPath);
                fileInfo.put("fileType", "gclog");
                files.add(fileInfo);
            }
            long nowSec = System.currentTimeMillis() / 1000L;
            for (Map<String, Object> f : files) {
                double mtime = f.get("mtime") instanceof Number ? ((Number) f.get("mtime")).doubleValue() : 0;
                String name = (String) f.get("filename");
                boolean active = (name != null && name.endsWith(".current"))
                        || (mtime == newestMtime && nowSec - mtime < GC_LOG_ACTIVE_WINDOW_SEC);
                if (active) f.put("active", true);
            }
        }
        result.put("files", files);
        return result;
    }

    /** sosreport 아카이브 이름 — sos 가 붙이는 {@code sosreport-<host>-<날짜>-<난수>.tar.xz}(.gz/.bz2). 체크섬 파일은 뺀다. */
    static final String SOSREPORT_FIND_EXPR =
            "-name 'sosreport-*.tar*' ! -name '*.sha256' ! -name '*.md5' ! -name '*.gpg'";

    /**
     * sosreport 경로의 원격 find 명령(2026-12-23). 경로 바로 아래만 본다({@code /var/tmp} 를 깊이 훑지 않는다).
     * sosreport 는 보통 root 0600 이라 수집 계정이 못 읽는다 — 줄 앞에 {@code R|}(읽을 수 있음)/{@code N|} 을 붙여 화면이 미리 알린다.
     */
    static String sosReportFindCommand(String sosPath) {
        String q = shellSingleQuote(sosPath);
        String fmt = "%T@|%TY-%Tm-%Td %TH:%TM|%s|%p\\n";
        return "[ -d " + q + " ] || { echo SOS_PATH_NOT_FOUND >&2; exit 2; }; "
             + "[ -r " + q + " ] || { echo SOS_PATH_NOT_READABLE >&2; exit 3; }; "
             + "find " + q + " -maxdepth 1 -type f " + SOSREPORT_FIND_EXPR
             + " \\( -readable -printf 'R|" + fmt + "' -o -printf 'N|" + fmt + "' \\) || true";
    }

    /** sosreport 단일 경로 스캔 — error/errorCode/files 키 반환. */
    private Map<String, Object> scanSosReportPath(TargetServer server, String sosPath) throws Exception {
        Map<String, Object> result = new HashMap<>();
        List<Map<String, Object>> files = new ArrayList<>();
        String[] cmd = buildSshCommand(server, sosReportFindCommand(sosPath));
        ProcessResult pr = executeCommand(cmd, SSH_TIMEOUT_SEC);

        if (pr.exitCode == 2) {
            result.put("errorCode", "DUMP_PATH_NOT_FOUND");
            result.put("error", "원격 sosreport 경로가 존재하지 않습니다: " + sosPath);
            logger.warn("[RemoteDump] sosreport path not found on {}: {}", server.getName(), sosPath);
        } else if (pr.exitCode == 3) {
            result.put("errorCode", "DUMP_PATH_NOT_READABLE");
            result.put("error", "원격 sosreport 경로 읽기 권한이 없습니다: " + sosPath);
            logger.warn("[RemoteDump] sosreport path not readable on {} (user={}): {}", server.getName(), server.getSshUser(), sosPath);
        } else if (pr.exitCode != 0) {
            String errorMsg = sshFailureReason(pr.exitCode, pr.stdout, pr.stderr);
            result.put("errorCode", sshFailureCode(pr.stdout, pr.stderr));
            result.put("error", "SSH 오류: " + errorMsg);
            logger.warn("[RemoteDump] SSH error on {} sosreport path={}: exit={}, reason={}", server.getName(), sosPath, pr.exitCode, errorMsg);
        } else {
            String nonFatal = stripBanners(pr.stderr, 5);
            if (!nonFatal.isEmpty()) logger.info("[RemoteDump] find non-fatal stderr on {} sosreport path={}: {}", server.getName(), sosPath, nonFatal);
            File localDir = localDirFor(SCAN_SOSREPORT);
            for (String line : pr.stdout.split("\n")) {
                Map<String, Object> fileInfo = parseSosReportLine(line);
                if (fileInfo == null) continue;
                String matchedLocalFilename = findTransferredLocal(server, (String) fileInfo.get("filename"), (String) fileInfo.get("path"),
                        (Long) fileInfo.get("size"), local -> new File(localDir, local).exists());
                boolean transferred = matchedLocalFilename != null;
                boolean analyzed = transferred && sosReportAnalyzerService != null
                        && sosReportAnalyzerService.find(matchedLocalFilename)
                                .map(e -> com.heapdump.analyzer.model.entity.SosReportAnalysisEntity.STATUS_SUCCESS.equals(e.getStatus())).orElse(false);
                fileInfo.put("transferred", transferred);
                fileInfo.put("analyzed", analyzed);
                if (matchedLocalFilename != null) fileInfo.put("localFilename", matchedLocalFilename);
                fileInfo.put("sourceDumpPath", sosPath);
                fileInfo.put("fileType", SCAN_SOSREPORT);
                files.add(fileInfo);
            }
        }
        result.put("files", files);
        return result;
    }

    /** {@code R|mtime|date|size|path} 한 줄 → 파일 정보. 앞 표지가 {@code N} 이면 {@code readable=false}. 모양이 다르면 null. */
    Map<String, Object> parseSosReportLine(String line) {
        if (line == null) return null;
        String l = line.trim();
        if (l.length() < 3 || l.charAt(1) != '|' || (l.charAt(0) != 'R' && l.charAt(0) != 'N')) return null;
        Map<String, Object> info = parsePrintfLine(l.substring(2));
        if (info == null) return null;
        if (l.charAt(0) == 'N') info.put("readable", false);
        return info;
    }

    /**
     * 코어파일 단일 경로 스캔 — Linux core 파일(core, core.*, *.core) 탐지.
     * 파일 권한(600/400)으로 read 불가한 경우에도 find+ls로 파일 존재는 확인.
     * scanExecutable=true면 각 파일에 대해 file 명령으로 실행파일 경로 추출 시도.
     */
    private Map<String, Object> scanCorePath(TargetServer server, String corePath) throws Exception {
        Map<String, Object> result = new HashMap<>();
        List<Map<String, Object>> files = new ArrayList<>();

        String safePath = corePath.replace("'", "'\\''");
        // 2>/dev/null || true : 하위 파일 권한 부족으로 Permission denied 발생해도 통과.
        // 코어파일은 root:root 600/400이 일반적이라 sshUser가 속성은 볼 수 있어도
        // 파일 내용을 읽을 수 없는 경우가 많음. find -printf 는 디렉토리 execute 권한만 있으면 동작.
        // -printf: epoch mtime(%T@) + 정렬가능 날짜 + 크기 + 경로 ('|' 구분). 파일별 ls fork 제거.
        String findCmd =
            "[ -d '" + safePath + "' ] || { echo HEAPDUMP_PATH_NOT_FOUND >&2; exit 2; }; "
            + "[ -r '" + safePath + "' ] || { echo HEAPDUMP_PATH_NOT_READABLE >&2; exit 3; }; "
            + "find '" + safePath + "' -maxdepth 3 -type f \\( -name 'core' -o -name 'core.[0-9]*' -o -name '*.core' \\) "
            + "-printf '%T@|%TY-%Tm-%Td %TH:%TM|%s|%p\\n' 2>/dev/null || true";
        String[] cmd = buildSshCommand(server, findCmd);
        ProcessResult pr = executeCommand(cmd, SSH_TIMEOUT_SEC);

        if (pr.exitCode == 2) {
            result.put("errorCode", "DUMP_PATH_NOT_FOUND");
            result.put("error", "코어파일 경로가 존재하지 않습니다: " + corePath);
            logger.warn("[RemoteDump] Core path not found on {}: {}", server.getName(), corePath);
        } else if (pr.exitCode == 3) {
            result.put("errorCode", "DUMP_PATH_NOT_READABLE");
            result.put("error", "코어파일 경로 읽기 권한이 없습니다: " + corePath);
            logger.warn("[RemoteDump] Core path not readable on {} (user={}): {}",
                    server.getName(), server.getSshUser(), corePath);
        } else if (pr.exitCode != 0) {
            String errorMsg = sshFailureReason(pr.exitCode, pr.stdout, pr.stderr);
            result.put("errorCode", sshFailureCode(pr.stdout, pr.stderr));
            result.put("error", "SSH 오류: " + errorMsg);
            logger.warn("[RemoteDump] SSH core scan error on {} path={}: exit={}, reason={}",
                    server.getName(), corePath, pr.exitCode, errorMsg);
        } else {
            String nonFatal = stripBanners(pr.stderr, 5);
            if (!nonFatal.isEmpty()) {
                logger.info("[RemoteDump] core scan non-fatal stderr on {} path={}: {}",
                        server.getName(), corePath, nonFatal);
            }
            if (!pr.stdout.trim().isEmpty()) {
                // 1) 코어파일 메타 파싱 + 전송 여부 판정
                File localCoreDir = new File(config.getCoreDumpDirectory(), "dumpfiles");
                File localHeapDir = new File(config.getDumpFilesDirectory());
                for (String line : pr.stdout.split("\n")) {
                    line = line.trim();
                    if (line.isEmpty()) continue;
                    Map<String, Object> fileInfo = parsePrintfLine(line);
                    if (fileInfo != null) {
                        Long size = (Long) fileInfo.get("size");
                        String filename = (String) fileInfo.get("filename");
                        String matchedLocalFilename = findTransferredLocal(server, filename, (String) fileInfo.get("path"), size,
                                local -> new File(localCoreDir, local).exists()
                                        || new File(localHeapDir, local).exists()
                                        || new File(localHeapDir, local + ".gz").exists());
                        boolean transferred = matchedLocalFilename != null;
                        fileInfo.put("transferred", transferred);
                        if (matchedLocalFilename != null) fileInfo.put("localFilename", matchedLocalFilename);
                        fileInfo.put("analyzed", false);
                        fileInfo.put("sourceDumpPath", corePath);
                        fileInfo.put("fileType", "core");
                        files.add(fileInfo);
                    }
                }

                // 2) 실행파일 탐지 — 파일별 SSH 대신 단일 배치 `file` 호출(성능 핵심).
                if (server.isScanExecutable() && !files.isEmpty()) {
                    List<String> corePaths = new ArrayList<>();
                    for (Map<String, Object> fi : files) {
                        String p = (String) fi.get("path");
                        if (p != null) corePaths.add(p);
                    }
                    Map<String, String[]> execMap = detectExecutablesBatch(server, corePaths);
                    for (Map<String, Object> fi : files) {
                        String[] info = execMap.get(fi.get("path"));
                        if (info == null) continue;
                        if (info[0] != null) fi.put("executablePath", info[0]);     // execfn (실행파일)
                        if (info[1] != null) fi.put("executableCommand", info[1]);  // from (실행명령, 참고용)
                        if (info[2] != null) fi.put("executableWarning", info[2]);
                    }
                }
            }
        }
        result.put("files", files);
        return result;
    }

    private static final int FILE_BATCH_SIZE = 150;       // 단일 `file` 호출당 코어파일 수 상한
    private static final int FILE_BATCH_TIMEOUT_SEC = 90;  // 배치 file 명령 타임아웃
    private static final java.util.regex.Pattern EXECFN_PAT =
            java.util.regex.Pattern.compile("execfn:\\s*'([^']+)'");
    private static final java.util.regex.Pattern FROM_PAT =
            java.util.regex.Pattern.compile("from\\s+'([^']+)'");

    /**
     * 여러 코어파일의 실행파일 정보를 단일 SSH `file` 호출(들)로 일괄 추출 — 파일별 SSH 왕복 제거(성능 핵심).
     * 반환: path → [executablePath(execfn), executableCommand(from), warning]. 각 요소 미상 시 null.
     * - executablePath 는 **execfn 만** 사용(실제 실행 바이너리 경로). from 은 실행명령(참고용)이라 path 로 쓰지 않음.
     */
    private Map<String, String[]> detectExecutablesBatch(TargetServer server, List<String> paths) {
        Map<String, String[]> out = new HashMap<>();
        if (paths == null || paths.isEmpty()) return out;
        for (int start = 0; start < paths.size(); start += FILE_BATCH_SIZE) {
            List<String> chunk = paths.subList(start, Math.min(start + FILE_BATCH_SIZE, paths.size()));
            try {
                StringBuilder sb = new StringBuilder("file");
                for (String p : chunk) sb.append(" '").append(p.replace("'", "'\\''")).append("'");
                sb.append(" 2>&1 || true");
                String[] cmd = buildSshCommand(server, sb.toString());
                ProcessResult pr = executeCommand(cmd, FILE_BATCH_TIMEOUT_SEC);
                for (String line : pr.stdout.split("\n")) {
                    line = line.trim();
                    if (line.isEmpty()) continue;
                    // `file` 출력은 "경로: 설명" — 경로엔 ": " 가 없으므로 첫 ": " 로 분리
                    int idx = line.indexOf(": ");
                    if (idx < 0) continue;
                    String path = line.substring(0, idx);
                    String desc = line.substring(idx + 2);
                    out.put(path, parseFileDesc(desc));
                }
            } catch (Exception e) {
                logger.debug("[RemoteDump] detectExecutablesBatch chunk failed (start={}): {}", start, e.getMessage());
            }
        }
        return out;
    }

    /**
     * `file` 명령 설명부 파싱 → [execfn 실행파일 경로, from 실행명령, warning].
     * execfn 이 실제 실행 바이너리 경로(전송 대상), from 은 실행 시 명령행(참고용 표시).
     */
    private String[] parseFileDesc(String desc) {
        if (desc == null) desc = "";
        if (desc.contains("Permission denied") || desc.contains("cannot open")) {
            return new String[]{null, null, "파일 읽기 권한 부족 (chmod 또는 sudo 필요)"};
        }
        String execfn = null, fromCmd = null;
        java.util.regex.Matcher m1 = EXECFN_PAT.matcher(desc);
        if (m1.find()) execfn = m1.group(1);
        java.util.regex.Matcher m2 = FROM_PAT.matcher(desc);
        if (m2.find()) fromCmd = m2.group(1);

        if (execfn == null && fromCmd == null) {
            if (desc.contains("core file")) {
                return new String[]{null, null, "실행파일 정보(execfn)를 추출할 수 없습니다"};
            }
            return new String[]{null, null, "코어파일 형식이 아닙니다: "
                    + desc.substring(0, Math.min(80, desc.length()))};
        }
        // execfn 없이 from 만 있는 경우: 실행명령은 표시하되 전송 가능한 실행파일 경로는 없음
        String warn = (execfn == null) ? "실행파일 경로(execfn) 없음 — 실행명령만 확인됨" : null;
        return new String[]{execfn, fromCmd, warn};
    }

    // 6자 이상 연속된 프레임/룰(rule) 문자 (=, -, _, *, #, ~, +) — 배너 구분선 탐지용.
    private static final java.util.regex.Pattern RULE_RUN =
            java.util.regex.Pattern.compile("[=\\-_*#~+]{6,}");
    // 트림 후 프레임 문자(+ 공백/가운뎃점/화살표)만으로 구성된 라인 — 순수 장식 라인.
    private static final java.util.regex.Pattern FRAME_ONLY =
            java.util.regex.Pattern.compile("[=\\-_*#~+|<>·\\s]{3,}");
    // "1. ", "2) " 등 번호 매긴 고지 항목.
    private static final java.util.regex.Pattern NUMBERED_NOTICE =
            java.util.regex.Pattern.compile("^\\s*\\d+\\s*[.)]\\s");

    /**
     * SSH 로그인 배너/MOTD(법적 고지 등) 라인을 구조적으로 제거하고, 실제 find/ssh 에러로 보이는
     * 라인만 남겨 최대 maxLines 줄을 로깅용 한 줄로 묶는다. 남는 게 없으면 빈 문자열 → 호출자 로그 생략.
     * 비ASCII 블랭킷 삭제는 하지 않음 (decodeStderr 로 복원된 한글 '진짜' 에러 보존).
     */
    static String stripBanners(String stderr, int maxLines) {
        if (stderr == null || stderr.trim().isEmpty()) return "";
        List<String> kept = new ArrayList<>();
        for (String l : stderr.split("\n")) {
            String t = l.trim();
            if (t.isEmpty()) continue;
            if (isBannerLine(t)) continue;
            kept.add(t);
        }
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (String t : kept) {
            if (shown > 0) sb.append(" | ");
            sb.append(t);
            if (++shown >= maxLines) break;
        }
        if (kept.size() > shown) sb.append(" (외 ").append(kept.size() - shown).append("줄)");
        return sb.toString();
    }

    /** 트림된 한 줄이 SSH 배너/MOTD 장식·고지 라인인지 구조적으로 판정. */
    static boolean isBannerLine(String t) {
        if (FRAME_ONLY.matcher(t).matches()) return true;      // 순수 프레임/구분선
        if (t.startsWith("|") || t.endsWith("|")) return true;  // 액자형 텍스트 라인
        if (RULE_RUN.matcher(t).find()) return true;            // ====== 류 룰 포함
        if (NUMBERED_NOTICE.matcher(t).find()) return true;     // "1. ..." 번호 고지
        if (t.indexOf('�') >= 0) return true;    // 디코딩 실패 잔재(U+FFFD 치환문자)
        return false;
    }

    /** 하위 호환용 */
    public List<Map<String, Object>> scanRemoteDumps(TargetServer server) {
        Map<String, Object> result = scanRemoteDumpsWithStatus(server);
        return (List<Map<String, Object>>) result.getOrDefault("files", Collections.emptyList());
    }

    /**
     * 원격 코어 원본명으로 이미 전송된 로컬 코어파일명을 조회 (코어덤프 dumpfiles 디렉터리에 실존하는 SUCCESS 로그).
     * 실행파일을 "{coreLocal}.exec" 로 저장해 자동 페어링하기 위한 lookup. 없으면 null.
     */
    public String findTransferredCoreLocalName(TargetServer server, String coreRemoteName) {
        if (coreRemoteName == null) return null;
        File coreDir = new File(config.getCoreDumpDirectory(), "dumpfiles");
        List<DumpTransferLog> logs = transferLogRepository
                .findByServerIdAndRemoteFilenameAndTransferStatusOrderByCompletedAtDesc(
                        server.getId(), coreRemoteName, "SUCCESS");
        for (DumpTransferLog l : logs) {
            String local = l.getFilename();
            if (local != null && new File(coreDir, local).exists()) return local;
        }
        return null;
    }

    /** 전송 진행률 콜백 — bytesTransferred / totalBytes (-1이면 unknown). 예외는 호출자에서 swallow. */
    public interface TransferProgressListener {
        void onProgress(long bytes, long total);
    }

    /**
     * 원격 파일을 SCP로 로컬에 전송 (2단계: 임시경로 → 최종경로)
     * Phase 1: SCP를 sscuser로 실행 → 임시 디렉토리에 저장
     * Phase 2: StoreFiles.moveNoReplace 로 앱 계정 권한으로 최종 경로에 이동
     */
    public DumpTransferLog transferFile(TargetServer server, String remoteFilePath) {
        return transferFile(server, remoteFilePath, "heap", null);
    }

    public DumpTransferLog transferFile(TargetServer server, String remoteFilePath,
                                        TransferProgressListener listener) {
        return transferFile(server, remoteFilePath, "heap", listener);
    }

    public DumpTransferLog transferFile(TargetServer server, String remoteFilePath, String fileType) {
        return transferFile(server, remoteFilePath, fileType, null);
    }

    public DumpTransferLog transferFile(TargetServer server, String remoteFilePath,
                                        String fileType,
                                        TransferProgressListener listener) {
        return transferFile(server, remoteFilePath, fileType, null, listener);
    }

    /**
     * 진행률 콜백 버전. listener가 null이 아닐 때만 SCP 진행 중 임시 파일 크기를 폴링하여 보고.
     * fileType: "core"/"coreexec" → 코어덤프 디렉터리, 나머지 → 힙덤프 디렉터리.
     * targetFilename: 지정 시 로컬 저장명으로 사용(예: 코어 실행파일을 "{coreLocal}.exec" 로 저장해 자동 페어링).
     *                 null 이면 원격 원본명 사용.
     */
    public DumpTransferLog transferFile(TargetServer server, String remoteFilePath,
                                        String fileType, String targetFilename,
                                        TransferProgressListener listener) {
        // 원격 경로는 사용자 입력(/api/servers/{id}/transfer, /transfer/stream)이며 셸 문자열에 실린다 — 문자 검사 + 설정 경로 하위 검사.
        validateRemotePath(remoteFilePath);
        if (!"coreexec".equals(fileType) && !isUnderConfiguredPaths(server, remoteFilePath, fileType)) {
            throw new IllegalArgumentException("원격 경로가 서버에 설정된 덤프 경로 밖입니다: " + remoteFilePath);
        }
        // 원격 원본명 — rename 후에도 변하지 않는 식별자 (scan transferred 판정 키)
        final String remoteFilename = new File(remoteFilePath).getName();
        String filename = (targetFilename != null && !targetFilename.isBlank())
                ? targetFilename : remoteFilename;
        DumpTransferLog log = new DumpTransferLog();
        log.setServerId(server.getId());
        log.setFilename(filename);
        log.setRemoteFilename(remoteFilename);
        log.setRemotePath(remoteFilePath);
        log.setTransferStatus("IN_PROGRESS");
        log.setStartedAt(LocalDateTime.now());
        transferLogRepository.save(log);

        File tempFile = null;
        File localDir = null;
        String reservedName = null;
        final String requestedName = filename;

        try {
            // core(코어덤프) / coreexec(코어의 실행 바이너리) 는 코어덤프 dumpfiles, gclog 는 GC 로그 dumpfiles, 그 외(힙) 는 힙 dumpfiles
            boolean toCoreDir = "core".equals(fileType) || "coreexec".equals(fileType);
            boolean isGcLog = "gclog".equals(fileType);
            boolean isSos = SCAN_SOSREPORT.equals(fileType);
            log.setFileType(isSos ? SCAN_SOSREPORT : isGcLog ? "gclog" : toCoreDir ? fileType : "heap");
            localDir = localDirFor(fileType);
            if (!localDir.exists()) localDir.mkdirs();

            // 로컬 이름 결정 + 예약 — 파일 존재 · 저장소별 점유(nameTaken) · 다른 전송의 예약 중 하나라도 걸리면 회피명
            java.util.function.Predicate<String> taken = nameTaken(fileType, localDir);
            reservedName = reserveLocalName(localDir, requestedName, taken, LocalDateTime.now());
            if (!reservedName.equals(requestedName)) {
                logger.info("[RemoteDump] Local name collision: {} → {} (server={})",
                        requestedName, reservedName, server.getName());
                filename = reservedName;
                log.setFilename(filename);
            }

            // 원격 총 크기 사전 조회 (실패해도 전송은 진행 — 진행률은 미정)
            long totalBytes = -1L;
            if (listener != null || isSos) {
                totalBytes = fetchRemoteFileSize(server, remoteFilePath);
                if (listener != null) safeProgress(listener, 0L, totalBytes);
            }
            // sosreport 는 업로드와 같은 크기 상한을 받기 전에 본다 — 수 GB 를 받아 놓고 거부하지 않게
            if (isSos && sosReportAnalyzerService != null && totalBytes > sosReportAnalyzerService.maxFileBytes()) {
                throw new IllegalStateException("sosreport 상한(" + (sosReportAnalyzerService.maxFileBytes() >> 20) + " MB)을 넘는 파일입니다 ("
                        + formatBytes(totalBytes) + ").");
            }

            // Phase 1: SCP → 임시 경로 (sscuser 쓰기 가능)
            String tempFileName = java.util.UUID.randomUUID().toString().substring(0, 8) + "_" + filename;
            tempFile = new File(scpTempDir, "heapdump_transfer_" + tempFileName);

            String[] cmd = buildScpCommand(server, remoteFilePath, tempFile.getAbsolutePath());
            ProcessResult pr = (listener != null)
                    ? executeCommandWithProgress(cmd, SCP_TIMEOUT_SEC, tempFile, totalBytes, listener)
                    : executeCommand(cmd, SCP_TIMEOUT_SEC);

            boolean received = pr.exitCode == 0 && tempFile.exists() && tempFile.length() > 0;
            // 받은 것이 sosreport 인지 내용으로 확인한 뒤에만 저장소에 넣는다(업로드와 같은 판정)
            String rejected = received && isSos ? sosReportRejectReason(tempFile) : null;
            if (rejected != null) {
                cleanupTempFile(tempFile);
                log.setTransferStatus("FAILED");
                log.setErrorMessage(rejected);
                log.setCompletedAt(LocalDateTime.now());
                logger.warn("[RemoteDump] sosreport rejected: {} from {} — {}", filename, server.getName(), rejected);
            } else if (received) {
                long finalSize = tempFile.length();
                if (listener != null) safeProgress(listener, finalSize, totalBytes > 0 ? totalBytes : finalSize);

                // Phase 2: 임시 파일 → 최종 경로 (앱 계정 권한으로 이동). 덮어쓰지 않는다 — 그 사이 업로드·수동 복사가 같은 이름을 만들었으면 새 이름으로
                File localFile = moveIntoPlace(tempFile, localDir, reservedName, requestedName, taken);
                if (!localFile.getName().equals(reservedName)) {
                    reservedName = localFile.getName();
                    filename = reservedName;
                    log.setFilename(filename);
                }

                log.setTransferStatus("SUCCESS");
                log.setFileSize(localFile.length());
                log.setCompletedAt(LocalDateTime.now());
                logger.info("[RemoteDump] Transfer success: {} from {} ({}bytes)",
                        filename, server.getName(), localFile.length());
                // 힙·GC 로그 전송이면 같은 접속으로 그 서버의 JVM 설정을 수집해 둔다 — 실패해도 전송은 SUCCESS.
                if (!toCoreDir && !isSos) log.setJvmInfo(captureJvmInfo(server, remoteFilePath, fileType));
            } else {
                cleanupTempFile(tempFile);
                String errorMsg = cleanSshError(pr.stderr);
                if (errorMsg.isEmpty()) errorMsg = "파일 전송 실패 (exit " + pr.exitCode + ")";
                log.setTransferStatus("FAILED");
                log.setErrorMessage(errorMsg);
                log.setCompletedAt(LocalDateTime.now());
                logger.error("[RemoteDump] SCP failed: {} from {} — {}",
                        filename, server.getName(), errorMsg);
            }
        } catch (Exception e) {
            cleanupTempFile(tempFile);
            log.setTransferStatus("FAILED");
            log.setErrorMessage(e.getMessage());
            log.setCompletedAt(LocalDateTime.now());
            logger.error("[RemoteDump] Transfer error: {}", e.getMessage());
        } finally {
            releaseLocalName(localDir, reservedName);
        }

        transferLogRepository.save(log);
        // GC 로그면 분석 이력에 등록(NOT_ANALYZED) + 자동 매칭 1차 시도 — 등록 실패가 전송 결과를 바꾸지는 않는다
        if ("gclog".equals(fileType) && "SUCCESS".equals(log.getTransferStatus()) && gcLogAnalyzerService != null) {
            try { gcLogAnalyzerService.registerTransferred(log, server); }
            catch (Exception e) { logger.warn("[GcLog] register after transfer failed file={} — {}", log.getFilename(), e.getMessage()); }
        }
        // sosreport 면 분석 이력에 등록(NOT_ANALYZED) — 등록 실패가 전송 결과를 바꾸지는 않는다
        if (SCAN_SOSREPORT.equals(fileType) && "SUCCESS".equals(log.getTransferStatus()) && sosReportAnalyzerService != null) {
            try {
                sosReportAnalyzerService.registerTransferred(log.getFilename(), log.getFileSize() == null ? 0L : log.getFileSize(), null, server.getName());
            } catch (Exception e) {
                logger.warn("[SosReport] register after transfer failed file={} — {}", log.getFilename(), e.getMessage());
            }
        }
        return log;
    }

    /** 받은 파일이 sosreport 가 아니면 사유, 맞으면 null. 크기 상한도 여기서 한 번 더 본다(원격 크기 조회가 실패했을 수 있다). */
    String sosReportRejectReason(File received) {
        if (sosReportAnalyzerService == null) return null;
        if (received.length() > sosReportAnalyzerService.maxFileBytes()) {
            return "sosreport 상한(" + (sosReportAnalyzerService.maxFileBytes() >> 20) + " MB)을 넘는 파일입니다.";
        }
        return sosReportAnalyzerService.looksLikeSosReport(received) ? null
                : "sosreport 아카이브가 아닙니다(받은 파일 안에 sos_commands 가 없습니다).";
    }

    /**
     * 스캔 '전송됨' 판정 (2026-09-14) — 이 서버에서 <b>같은 원격 파일</b>(원격 전체 경로 + 크기)을 받은 SUCCESS 기록 중, 로컬 파일이 실존하는
     * 가장 최근 기록의 로컬 이름. 없으면 null.
     * <p>⚠ 종전엔 원격 <b>파일명</b>만 봐서, 한 서버의 서로 다른 디렉토리에 있는 같은 이름·같은 크기 파일(인스턴스별 {@code gc.log} 가 흔하다)을
     * 이미 전송된 것으로 판정해 자동 전송에서 조용히 빠졌다. {@code remote_path} 가 없는 옛 기록은 종전처럼 이름·크기로 인정한다(재전송 폭주 방지).
     * 조회 자체는 기존 인덱스(서버·원격명·크기·상태)를 그대로 쓰고 경로는 메모리에서 거른다.
     */
    String findTransferredLocal(TargetServer server, String remoteFilename, String remotePath, Long size,
                                java.util.function.Predicate<String> localExists) {
        for (DumpTransferLog sl : transferLogRepository
                .findByServerIdAndRemoteFilenameAndFileSizeAndTransferStatusOrderByCompletedAtDesc(server.getId(), remoteFilename, size, "SUCCESS")) {
            String local = sl.getFilename();
            if (local == null) continue;
            if (sl.getRemotePath() != null && remotePath != null && !sameRemotePath(sl.getRemotePath(), remotePath)) continue;
            if (localExists.test(local)) return local;
        }
        return null;
    }

    /** 원격 경로 동일성 — 연속 슬래시·{@code /./} 만 정규화한다(심볼릭 링크·{@code ..} 는 원격에서만 알 수 있어 풀지 않는다). */
    static boolean sameRemotePath(String a, String b) {
        return normalizeRemotePath(a).equals(normalizeRemotePath(b));
    }

    static String normalizeRemotePath(String p) {
        String s = p.trim().replaceAll("/+", "/");
        String prev;
        do { prev = s; s = s.replace("/./", "/"); } while (!s.equals(prev));
        return s;
    }

    static String reservationKey(File dir, String name) {
        return dir.getAbsolutePath() + File.separator + name;
    }

    /**
     * 저장소별 "이름이 이미 쓰이는가"(파일 존재 외) — 회피명 판정에 더해진다(2026-09-14).
     * <ul>
     *   <li><b>gclog</b>: {@code gc_log_analysis} 에 같은 이름의 기록이 있음 — 파일을 디스크에서 지워도 기록(결과·AI·매칭)은 남는데,
     *       그 이름으로 새 파일을 받으면 {@code registerTransferred} 가 옛 기록을 이어 써서 <b>새 파일에 옛 분석 결과가 붙었다</b>.</li>
     *   <li><b>heap</b>: 짝이 되는 {@code .gz} 가 있음({@code X.hprof} ↔ {@code X.hprof.gz}) — 둘이 함께 있으면 기동 시
     *       {@code cleanupDuplicateGzFiles} 가 .gz 를 중복본으로 보고 지운다(다른 덤프의 압축 원본이 사라진다). 스캔도 둘을 같은 파일로 본다.</li>
     * </ul>
     */
    java.util.function.Predicate<String> nameTaken(String fileType, File localDir) {
        if ("gclog".equals(fileType)) {
            com.heapdump.analyzer.repository.GcLogAnalysisRepository repo = gcLogAnalysisRepository;
            return n -> repo != null && repo.existsByFilename(n);
        }
        if ("core".equals(fileType) || "coreexec".equals(fileType)) return n -> false;
        if (SCAN_SOSREPORT.equals(fileType)) {
            // 파일을 지워도 분석 기록은 남는다 — 그 이름으로 받으면 옛 결과가 새 파일에 붙어 보인다
            SosReportAnalyzerService svc = sosReportAnalyzerService;
            return n -> svc != null && svc.find(n).isPresent();
        }
        // 힙 덤프도 파일을 지우면 분석 결과가 남는다 — 물어볼 화면이 없는 전송은 이름을 바꿔 받는다
        return UniqueNames.inHeapDir(localDir).or(n -> analysisHistoryRepository
                .findByFilename(com.heapdump.analyzer.util.FileTypeRules.listingName(n))
                .filter(com.heapdump.analyzer.model.entity.AnalysisHistoryEntity::hasAnalysis).isPresent());
    }

    /**
     * 도착 디렉토리에서 쓸 이름을 고르고 예약한다 — 파일 존재 · {@code taken} · 다른 전송의 예약 중 하나라도 걸리면 {@link #dedupFilename} 회피명.
     * 돌려준 이름은 호출자가 {@link #releaseLocalName} 로 풀어야 한다.
     */
    String reserveLocalName(File dir, String filename, java.util.function.Predicate<String> taken, LocalDateTime now) {
        synchronized (reservedLocalNames) {
            java.util.function.Predicate<String> busy = n -> new File(dir, n).exists() || taken.test(n)
                    || reservedLocalNames.contains(reservationKey(dir, n));
            String name = busy.test(filename) ? dedupFilename(filename, now, busy) : filename;
            reservedLocalNames.add(reservationKey(dir, name));
            return name;
        }
    }

    void releaseLocalName(File dir, String name) {
        if (dir == null || name == null) return;
        synchronized (reservedLocalNames) {
            reservedLocalNames.remove(reservationKey(dir, name));
        }
    }

    boolean isReserved(File dir, String name) {
        synchronized (reservedLocalNames) {
            return reservedLocalNames.contains(reservationKey(dir, name));
        }
    }

    /**
     * 임시 파일을 예약한 이름으로 옮긴다 — ⚠ {@code Files.move} 로 되돌리지 말 것(REPLACE_EXISTING 이 없어도 동시 이동은 서로 덮어쓴다 — {@link StoreFiles}, 덮어쓰면 먼저 있던 파일이 사라진다).
     * 예약 밖의 경로(업로드·수동 복사)가 그 사이 같은 이름을 만들어 이동이 거부되면, 원래 이름({@code baseName}) 기준 회피명을 다시 예약해
     * 옮긴다(최대 5회). 예약은 최종 이름으로 넘어가며 호출자는 돌려받은 파일 이름을 풀어야 한다.
     */
    File moveIntoPlace(File temp, File dir, String reservedName, String baseName,
                       java.util.function.Predicate<String> taken) throws IOException {
        String name = reservedName;
        for (int attempt = 0; ; attempt++) {
            File target = new File(dir, name);
            try {
                // 받는 동안 짝(X ↔ X.gz)이나 기록이 생겼으면 이름이 같지 않아도 피한다
                if (attempt < 4 && taken.test(name)) throw new java.nio.file.FileAlreadyExistsException(name);
                StoreFiles.moveNoReplace(temp.toPath(), target.toPath());
                return target;
            } catch (java.nio.file.FileAlreadyExistsException e) {
                if (attempt >= 4) throw e;
                String next = reserveLocalName(dir, baseName, taken, LocalDateTime.now());
                releaseLocalName(dir, name);
                logger.warn("[RemoteDump] Local name taken during transfer: {} → {} (dir={})", name, next, dir);
                name = next;
            }
        }
    }

    /** 파일 종류별 로컬 도착 디렉토리. */
    File localDirFor(String fileType) {
        if ("core".equals(fileType) || "coreexec".equals(fileType)) return new File(config.getCoreDumpDirectory(), "dumpfiles");
        if ("gclog".equals(fileType)) return new File(config.getGcLogDumpFilesDirectory());
        if (SCAN_SOSREPORT.equals(fileType)) return new File(config.getSosReportDumpFilesDirectory());
        return new File(config.getDumpFilesDirectory());
    }

    /**
     * 로컬 동명 파일 충돌 시 회피명 — 업로드와 같은 규칙({@link UniqueNames}, 이름_yyyyMMddHHmmss.확장자).
     * {@code busy} 가 참인 이름을 피한다 — 파일 존재 외에 저장소 기록·전송 예약까지 함께 보는 판정을 넘긴다(2026-09-14).
     */
    static String dedupFilename(String filename, LocalDateTime now, java.util.function.Predicate<String> busy) {
        return UniqueNames.timestamped(filename, now, busy);
    }

    // ── 코어 sysroot 라이브러리 번들 수집 ──────────────────────

    /** 원격 tar 스트리밍 타임아웃 — 라이브러리 번들은 통상 수십~수백 MB. */
    private static final int LIB_TAR_TIMEOUT_SEC = 600;

    /**
     * 검증된 원격 절대경로 목록을 단일 `tar -czh` 스트림으로 수신해 로컬 임시 tar.gz 파일로 저장.
     * -h(dereference): 코어 링크맵이 기록한 경로(예: /lib64/libc.so.6 심볼릭 링크)를 일반 파일로
     * 실체화해야 gdb 의 sysroot 조회가 그 경로에서 파일을 찾는다. 댕글링 링크·권한 부족 파일은
     * --ignore-failed-read 로 건너뛴다(누락분은 호출자가 해제 후 대조해 보고).
     * 2-phase 패턴: sscuser(wrapWithLocalUser) 가 scpTempDir 에 수신 → 호출자가 해제 후 임시 파일 삭제.
     *
     * ⚠ absPaths 는 호출자가 화이트리스트 정규식으로 검증한 경로만 넘겨야 한다
     *   (코어의 gdb 출력 유래 = 신뢰 불가 입력 — 명령 주입 방지).
     */
    public File fetchRemoteLibBundle(TargetServer server, List<String> absPaths) throws Exception {
        String remoteCmd = libBundleTarCommand(absPaths);

        File tempFile = new File(scpTempDir,
                "heapdump_libs_" + java.util.UUID.randomUUID().toString().substring(0, 8) + ".tar.gz");
        String localCmd = buildSshCommandString(server, remoteCmd)
                + " > " + shellSingleQuote(tempFile.getAbsolutePath());

        ProcessResult pr = executeCommand(wrapWithLocalUser(localCmd), LIB_TAR_TIMEOUT_SEC);
        // tar 는 일부 파일 소실 시에도 2 를 반환하지만 아카이브 자체는 유효 — gzip 매직으로 실질 판정
        boolean archiveOk = tempFile.exists() && tempFile.length() > 2 && hasGzipMagic(tempFile);
        if (!archiveOk || pr.exitCode > 2) {
            cleanupTempFile(tempFile);
            String err = cleanSshError(pr.stderr);
            if (err.isEmpty()) err = "라이브러리 번들 수신 실패 (exit " + pr.exitCode + ")";
            throw new com.heapdump.analyzer.util.UserFacingException(err);
        }
        if (pr.exitCode != 0) {
            logger.warn("[RemoteDump] Lib bundle partial (exit {}): server={}, stderr={}",
                    pr.exitCode, server.getName(), cleanSshError(pr.stderr));
        }
        logger.info("[RemoteDump] Lib bundle received: server={}, paths={}, size={}bytes",
                server.getName(), absPaths.size(), tempFile.length());
        return tempFile;
    }

    /**
     * 라이브러리 번들용 원격 tar 명령. {@code -C /} 뒤 상대경로로 묶어 해제 시 절대경로 미러 구조가 그대로 재현된다.
     *
     * <p>경로는 코어의 gdb 출력 유래(신뢰 불가)다. 작은따옴표는 <b>셸</b> 해석만 막고 <b>tar 의 옵션</b> 해석은 막지 못한다 —
     * {@code /--remove-files} 가 앞 {@code /} 를 떼면 tar 옵션이 되어 원격 파일을 지웠다(보안 조사 S4-002, CLAUDE.md 함정 109).
     * 그래서 두 겹으로 막는다: {@code -} 로 시작하는 경로 조각 거부 + 파일 목록 앞 {@code --}(옵션 해석 끝).
     */
    static String libBundleTarCommand(List<String> absPaths) {
        if (absPaths == null || absPaths.isEmpty())
            throw new IllegalArgumentException("수집할 라이브러리 경로가 없습니다.");
        StringBuilder rels = new StringBuilder();
        for (String p : absPaths) {
            if (p == null || !p.startsWith("/") || p.contains("'") || p.contains("/-")
                    || p.chars().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("유효하지 않은 원격 경로: " + p);
            rels.append(" '").append(p.substring(1)).append('\'');
        }
        return "tar -czhf - --ignore-failed-read -C / --" + rels;
    }

    private static boolean hasGzipMagic(File f) {
        try (InputStream in = new java.io.FileInputStream(f)) {
            int b1 = in.read(), b2 = in.read();
            return b1 == 0x1f && b2 == 0x8b;
        } catch (IOException e) {
            return false;
        }
    }

    // ── JVM 힙 설정 수집 (2026-09-11) ─────────────────────────────

    /**
     * 원격 서버 java 프로세스의 -Xms/-Xmx 를 수집해 JSON(JvmHeapCapture.Capture)으로 돌려준다.
     * 스크립트는 고정 상수이고 remotePath 는 base64 안에 실려 로컬 셸을 거치지 않는다. 절대 던지지 않는다.
     * @param remoteFilePath 방금 전송한 덤프 경로(있으면 원격 mtime 도 같은 왕복에서 얻어 매칭에 쓴다). null 이면 후보 수집만.
     */
    public String captureJvmInfo(TargetServer server, String remoteFilePath) {
        return captureJvmInfo(server, remoteFilePath, "heap");
    }

    /**
     * 파일 종류별 매칭 — {@code gclog} 면 방금 가져온 로그 경로를 {@code -Xloggc}/{@code -Xlog} 로 쓰는 JVM 을 찾고
     * ({@link JvmHeapCapture#matchGcLog}), 그 외는 힙 덤프 매칭. 캐시는 종류와 무관하게 공유한다.
     */
    public String captureJvmInfo(TargetServer server, String remoteFilePath, String fileType) {
        JvmHeapCapture.Capture cap = null;
        try {
            CachedJvmCapture cached = server.getId() == null ? null : jvmCaptureCache.get(server.getId());
            if (cached != null && System.currentTimeMillis() - cached.atMillis() < JVM_CAPTURE_CACHE_MS) {
                cap = cached.capture();
                logger.debug("[JvmHeap] capture cache hit server={}", server.getName());
            } else {
                String[] cmd = buildSshCommand(server, JvmHeapCapture.buildRemoteCommand(remoteFilePath));
                ProcessResult pr = executeCommand(cmd, JVM_CAPTURE_TIMEOUT_SEC);
                cap = JvmHeapCapture.parseOutput(pr.stdout, System.currentTimeMillis() / 1000L);
                if (pr.exitCode != 0 || cap.truncated()) {
                    String err = cleanSshError(pr.stderr);
                    logger.warn("[JvmHeap] capture incomplete server={} exit={} truncated={} — {}",
                            server.getName(), pr.exitCode, cap.truncated(), err.isEmpty() ? "(stderr 없음)" : err);
                }
                if (server.getId() != null && !cap.truncated()) {
                    // 캐시에는 mtime 을 빼고 넣는다 — 다른 파일에 그 mtime 이 붙으면 재기동 판정이 틀린다.
                    jvmCaptureCache.put(server.getId(), new CachedJvmCapture(System.currentTimeMillis(),
                            new JvmHeapCapture.Capture(cap.schema(), cap.capturedAtEpoch(), cap.remoteNowEpoch(),
                                    cap.memTotal(), cap.memAvailable(), cap.procVisible(), false, null,
                                    cap.candidates(), null, null, java.util.List.of(), cap.note(), cap.remoteEnv())));
                }
            }
            String remoteName = remoteFilePath == null ? null : new File(remoteFilePath).getName();
            JvmHeapCapture.Match m = "gclog".equals(fileType)
                    ? JvmHeapCapture.matchGcLog(cap, remoteFilePath)
                    : JvmHeapCapture.match(cap, remoteName, JvmHeapCapture.dirOf(remoteFilePath), null, null);
            cap = cap.withMatch(m);
            JvmHeapCapture.Candidate hit = cap.matched();
            logger.info("[JvmHeap] capture server={} file={} candidates={} matched={} reason={} xmx={} flags={}",
                    server.getName(), remoteName, cap.candidates().size(),
                    hit == null ? "-" : "pid " + hit.pid(), m.reason(),
                    hit == null ? "-" : JvmHeapCapture.formatSizeOrNull(hit.xmxBytes()), m.flags());
            if (cap.candidates().isEmpty() && !cap.truncated()) {
                // 후보 0개 — 이유를 운영 로그에도 남긴다(2026-09-16: 로그만으로는 hidepid·java 없음·미지원 OS 를 가릴 수 없었다)
                JvmHeapCapture.NoCandidateReason why = JvmHeapCapture.diagnoseNoCandidates(cap, remoteName);
                JvmHeapCapture.RemoteEnv env = cap.remoteEnv();
                logger.info("[JvmHeap] no-candidates server={} diag={} procVisible={} user={} os={} procMount={}",
                        server.getName(), why == null ? "-" : why.code(), cap.procVisible(),
                        env == null ? "?" : env.user(), env == null ? "?" : env.os(), env == null ? "?" : env.procMountOpts());
            }
            return JvmHeapCapture.toJson(cap);
        } catch (Exception e) {
            logger.warn("[JvmHeap] capture failed server={} — {}", server.getName(), e.getMessage());
            JvmHeapCapture.Capture failed = new JvmHeapCapture.Capture(JvmHeapCapture.SCHEMA,
                    System.currentTimeMillis() / 1000L, null, 0, 0, -1, true, null,
                    java.util.List.of(), null, null, java.util.List.of(), PublicErrors.text(logger, "수집 실패", e));
            return JvmHeapCapture.toJson(failed);
        }
    }

    /** 테스트·재기동 없이 캐시를 비울 때. */
    public void clearJvmCaptureCache() {
        jvmCaptureCache.clear();
    }

    // ── 원격 경로 검증 ──────────────────────────────────────────

    /** 셸 문자열(로컬 bash -c → scp → 원격 셸)에 실리는 경로에서 허용하지 않는 문자. */
    private static final java.util.regex.Pattern REMOTE_PATH_FORBIDDEN =
            java.util.regex.Pattern.compile("[\\x00-\\x1f\\x7f\"\\\\$`;|&<>(){}\\[\\]*?!#]");

    /**
     * 원격 경로 문자 검사 — 절대경로, 제어문자·셸 메타문자·{@code ..} 세그먼트 금지.
     * 원격 경로는 USER 권한 사용자 입력이라 여기서 거르지 않으면 {@code $(…)} 가 로컬 sscuser 로 실행된다(2026-09-11 수정).
     */
    static void validateRemotePath(String remotePath) {
        if (remotePath == null || remotePath.isBlank()) throw new IllegalArgumentException("원격 경로가 비어 있습니다");
        if (!remotePath.startsWith("/")) throw new IllegalArgumentException("원격 경로는 절대경로여야 합니다: " + remotePath);
        if (REMOTE_PATH_FORBIDDEN.matcher(remotePath).find()) {
            throw new IllegalArgumentException("원격 경로에 허용되지 않는 문자가 있습니다: " + remotePath);
        }
        for (String seg : remotePath.split("/")) {
            if (seg.equals("..")) throw new IllegalArgumentException("원격 경로에 상위 디렉토리 참조가 있습니다: " + remotePath);
        }
        if (remotePath.length() > 1000) throw new IllegalArgumentException("원격 경로가 너무 깁니다");
    }

    /** heap/core/gclog 전송은 서버에 등록된 그 종류의 경로 하위여야 한다(코어 실행파일 페어링은 예외 — 호출자가 건너뜀). */
    static boolean isUnderConfiguredPaths(TargetServer server, String remotePath, String fileType) {
        java.util.List<String> roots;
        switch (fileType == null ? "heap" : fileType) {
            case "core": roots = server.getCoreDumpPaths(); break;
            case "gclog": roots = server.getGcLogPaths(); break;
            case SCAN_SOSREPORT: roots = server.getSosReportPaths(); break;
            default: roots = server.getDumpPaths();
        }
        if (roots == null) return false;
        for (String root : roots) {
            String r = root.trim();
            while (r.length() > 1 && r.endsWith("/")) r = r.substring(0, r.length() - 1);
            if (r.isEmpty()) continue;
            if (remotePath.startsWith(r.equals("/") ? "/" : r + "/")) return true;
        }
        return false;
    }

    /** SSH `stat -c %s` 로 원격 파일 크기 조회. 실패 시 -1. */
    private long fetchRemoteFileSize(TargetServer server, String remoteFilePath) {
        try {
            String safePath = remoteFilePath.replace("'", "'\\''");
            String[] statCmd = buildSshCommand(server,
                    "stat -c %s '" + safePath + "' 2>/dev/null || wc -c < '" + safePath + "'");
            ProcessResult pr = executeCommand(statCmd, SSH_TIMEOUT_SEC);
            if (pr.exitCode == 0) {
                String s = pr.stdout.trim();
                if (!s.isEmpty()) return Long.parseLong(s);
            }
        } catch (Exception e) {
            logger.debug("[RemoteDump] Failed to fetch remote size for {}: {}", remoteFilePath, e.getMessage());
        }
        return -1L;
    }

    private void safeProgress(TransferProgressListener listener, long bytes, long total) {
        try { listener.onProgress(bytes, total); }
        catch (Exception e) { logger.debug("[RemoteDump] 진행률 리스너 실패 — 전송은 계속: {}", e.toString()); }
    }

    /**
     * SCP 프로세스 실행 + 500ms마다 tempFile.length()로 진행률 보고.
     * executeCommand와 동일한 stdout/stderr 캡처 + waitFor + timeout.
     */
    private ProcessResult executeCommandWithProgress(String[] cmd, int timeoutSec,
                                                     File tempFile, long totalBytes,
                                                     TransferProgressListener listener) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(false);
        Process process = pb.start();
        liveProcesses.add(process);
        Thread monitor = null;
        try {
            StringBuilder stdout = new StringBuilder();
            ByteArrayOutputStream stderrBuf = new ByteArrayOutputStream();
            Thread outReader = startStdoutReader(process, stdout);
            Thread errReader = startStderrReader(process, stderrBuf);

            monitor = new Thread(() -> {
                while (process.isAlive()) {
                    long b = tempFile.exists() ? tempFile.length() : 0L;
                    safeProgress(listener, b, totalBytes);
                    try { Thread.sleep(500); } catch (InterruptedException e) { return; }
                }
            }, "remote-scp-progress");
            monitor.setDaemon(true);
            monitor.start();

            boolean finished = process.waitFor(timeoutSec, TimeUnit.SECONDS);
            if (!finished) {
                killProcessTree(process, "scp-timeout");
                throw new com.heapdump.analyzer.util.UserFacingException("원격 명령이 " + timeoutSec + "초 안에 끝나지 않았습니다");
            }
            ProcessTrees.joinQuietly(outReader, 5000);
            ProcessTrees.joinQuietly(errReader, 5000);
            return new ProcessResult(process.exitValue(), stdout.toString(), decodeStderr(stderrBuf.toByteArray()));
        } finally {
            if (monitor != null) monitor.interrupt();
            // 인터럽트·예외로 빠져나와도 runuser/bash 아래의 scp 가 남지 않게 한다 (S4-006)
            if (process.isAlive()) killProcessTree(process, "scp-abort");
            liveProcesses.remove(process);
        }
    }

    private void cleanupTempFile(File tempFile) {
        try {
            if (tempFile != null && tempFile.exists()) {
                if (tempFile.delete()) {
                    logger.debug("[RemoteDump] Cleaned up temp file: {}", tempFile.getAbsolutePath());
                } else {
                    logger.warn("[RemoteDump] Failed to delete temp file: {}", tempFile.getAbsolutePath());
                }
            }
        } catch (Exception e) {
            logger.warn("[RemoteDump] Error cleaning up temp file: {}", e.getMessage());
        }
    }

    /**
     * 자동 탐지 — 10초마다 체크, 설정된 주기가 경과했으면 스캔 실행.
     * scanHeap=true면 힙덤프, scanCore=true면 코어파일도 자동 전송.
     */
    @Scheduled(fixedDelay = 10000, initialDelay = 30000)
    public void autoDetectAndTransfer() {
        long now = System.currentTimeMillis();
        long elapsed = now - lastScanTime.get();
        if (elapsed < (long) scanIntervalSec * 1000) return;
        lastScanTime.set(now);

        List<TargetServer> servers = serverRepository.findByAutoDetectTrueAndEnabledTrue();
        for (TargetServer server : servers) {
            try {
                Map<String, Object> scanResult = scanRemoteDumpsWithStatus(server);

                if (scanResult.containsKey("error")) {
                    lastAutoScanErrors.put(server.getId(), (String) scanResult.get("error"));
                } else {
                    lastAutoScanErrors.remove(server.getId());
                }

                @SuppressWarnings("unchecked")
                List<Map<String, Object>> remoteDumps =
                        (List<Map<String, Object>>) scanResult.getOrDefault("files", Collections.emptyList());
                for (Map<String, Object> dump : remoteDumps) {
                    boolean transferred = (Boolean) dump.getOrDefault("transferred", false);
                    // 기록 중인 GC 로그(회전 전 최신 파일)는 잘린 채 오므로 자동 전송에서 건너뛴다 — 수동 전송은 허용
                    if (Boolean.TRUE.equals(dump.get("active"))) continue;
                    // sosreport 는 자동으로 가져오지 않는다 — 크고(수백 MB), 필요할 때 사람이 골라 받는다
                    if (SCAN_SOSREPORT.equals(dump.get("fileType"))) continue;
                    if (!transferred) {
                        String remotePath = (String) dump.get("path");
                        String fileType = (String) dump.getOrDefault("fileType", "heap");
                        logger.info("[AutoDetect] New {} file found on {}: {}", fileType, server.getName(), remotePath);
                        transferFile(server, remotePath, fileType);
                    }
                }
            } catch (Exception e) {
                String scanError = PublicErrors.text(logger, "자동 탐지 오류", e);
                lastAutoScanErrors.put(server.getId(), scanError);
                updateServerStatus(server, "FAIL", scanError);
                logger.warn("[AutoDetect] Error scanning server {}: {}", server.getName(), e.getMessage());
            }
        }
    }

    /**
     * 전송 이력 조회
     */
    public List<DumpTransferLog> getTransferLogs(Long serverId) {
        return transferLogRepository.findByServerIdOrderByStartedAtDesc(serverId);
    }

    // ── 서버 상태 업데이트 ─────────────────────────────────────

    private void updateServerStatus(TargetServer server, String status, String errorMsg) {
        try {
            server.setConnStatus(status);
            server.setLastError("OK".equals(status) ? null : errorMsg);
            server.setLastCheckedAt(LocalDateTime.now());
            serverRepository.save(server);
        } catch (Exception e) {
            logger.warn("[RemoteDump] Failed to update server status for {}: {}", server.getName(), e.getMessage());
        }
    }

    // ── Private helpers ──────────────────────────────────────

    private String[] buildSshCommand(TargetServer server, String remoteCommand) {
        return wrapWithLocalUser(buildSshCommandString(server, remoteCommand));
    }

    /**
     * ssh·scp 공통 옵션 — 두 빌더의 단일 출처(종전엔 손으로 복사돼 있었다).
     *
     * <p>{@code LogLevel=ERROR} 는 원격 sshd 로그인 배너를 끈다(2026-09-15). OpenSSH 클라이언트는 배너를 LogLevel INFO 이상에서만
     * stderr 로 내보내는데, 사내 서버 배너는 CP949 라 로컬 UTF-8 로케일의 ssh 가 유효하지 않은 바이트를 {@code \ooo} 8진 이스케이프로
     * 바꿔 출력한다 — 결과가 ASCII+유효 UTF-8 이라 {@link #decodeStderr} 의 strict 디코딩을 통과해 깨진 채 로그·오류 문구에 남고,
     * 오류 문구 앞자리를 차지해 scp 의 진짜 실패 원인을 밀어냈다. 인증·접속 실패는 ERROR/FATAL 이고 scp 원격 오류는 프로토콜
     * 메시지라 그대로 보인다. ⚠ {@code -q}(LogLevel=QUIET)로 바꾸지 말 것 — FATAL 까지 숨겨 접속 실패 원인이 사라진다.
     */
    static final String SSH_COMMON_OPTS =
            " -o StrictHostKeyChecking=no -o ConnectTimeout=10 -o BatchMode=yes -o LogLevel=ERROR"
            + " -o ServerAliveInterval=15 -o ServerAliveCountMax=4";

    /**
     * SSH 원격 명령 문자열 조립 (wrapWithLocalUser 이전 단계).
     *
     * <p>원격 명령은 로컬 셸({@code bash -c}/{@code runuser -c})에서 <b>작은따옴표</b>로 감싸 글자 그대로 ssh 에 넘긴다.
     * 종전엔 큰따옴표로 감싸고 {@code "} 만 이스케이프해서, 원격 명령 안의 {@code $(…)}·백틱이 <b>로컬에서</b> 먼저 실행됐다
     * — 원격 경로 값과 원격 서버가 돌려준 파일명(코어 {@code file} 일괄 호출)이 원격 명령에 들어가므로 주입 경로였다(보안 조사 S1-001).
     * 지금 원격 명령들은 {@code $}·백틱·{@code \$} 를 쓰지 않아 두 방식에서 ssh 가 받는 문자열이 같다
     * ({@code RemoteDumpCommandQuotingTest} 가 실제 bash 로 대조한다).
     *
     * <p>{@code user@host} 는 따옴표 없이 붙는 자리라 {@link #validateSshTarget} 를 통과한 값만 쓴다. (CLAUDE.md 함정 100)
     */
    static String buildSshCommandString(TargetServer server, String remoteCommand) {
        validateSshTarget(server);
        return "ssh"
                + SSH_COMMON_OPTS
                + " -p " + server.getPort()
                + " " + server.getSshUser() + "@" + server.getHost()
                + " " + shellSingleQuote(remoteCommand);
    }

    /** 로컬 셸용 작은따옴표 인용 — 안의 {@code '} 는 {@code '\''} 로 끊어 잇는다. 따옴표 안에서는 아무것도 해석되지 않는다. */
    static String shellSingleQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    // ── SSH 접속 대상 검증 (보안 조사 S1-001, 2026-12-11) ─────────────

    /** 호스트: 영문·숫자로 시작(옵션으로 읽히는 {@code -} 시작 차단), 이후 영문·숫자·{@code . _ : -}. IPv4·IPv6·호스트명. */
    private static final java.util.regex.Pattern SSH_HOST_ALLOWED =
            java.util.regex.Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,252}");
    /** 계정: 영문·숫자·{@code _} 로 시작, 이후 영문·숫자·{@code . _ -}, 최대 32자(리눅스 계정명 규칙). */
    private static final java.util.regex.Pattern SSH_USER_ALLOWED =
            java.util.regex.Pattern.compile("[A-Za-z0-9_][A-Za-z0-9._-]{0,31}");

    /**
     * 서버의 host·sshUser·port 검사 — 둘 다 ssh·scp 명령 문자열에 따옴표 없이 {@code user@host} 로 들어간다.
     * 종전엔 서버 등록·수정이 값을 검사하지 않아 {@code host} 에 {@code ;}·{@code $(…)} 를 넣으면 로컬 셸 명령이 됐다
     * (USER 권한, 자동 스캔으로도 실행). 등록 시({@code ServerController})와 명령 조립 시(여기) 두 번 검사한다 — DB 에 이미 들어간 값도 막는다.
     */
    public static void validateSshTarget(TargetServer server) {
        String host = server.getHost();
        if (host == null || !SSH_HOST_ALLOWED.matcher(host).matches()) {
            throw new IllegalArgumentException("호스트는 영문·숫자로 시작하고 영문·숫자와 . _ : - 만 쓸 수 있습니다");
        }
        String user = server.getSshUser();
        if (user == null || !SSH_USER_ALLOWED.matcher(user).matches()) {
            throw new IllegalArgumentException("SSH 계정은 영문·숫자·_ 로 시작하고 영문·숫자와 . _ - 만 쓸 수 있습니다(최대 32자)");
        }
        if (server.getPort() < 1 || server.getPort() > 65535) {
            throw new IllegalArgumentException("포트는 1~65535 사이여야 합니다");
        }
    }

    private String[] buildScpCommand(TargetServer server, String remotePath, String localPath) {
        return wrapWithLocalUser(scpCommandString(server, remotePath, localPath));
    }

    /**
     * scp 명령 문자열. 원격 경로는 세 곳을 지난다 — ① 로컬 {@code bash -c}(runuser) ② 원격 사용자 셸({@code scp -f <src>})
     * ③ scp 클라이언트의 파일명 검사. ③ 이 함정이다: OpenSSH 8.0+ 의 scp 는 (CVE-2019-6111 대응) 서버가 돌려준 파일명을
     * <b>①을 지난 뒤 자기가 받은 인자</b>의 basename 과 {@code fnmatch} 로 비교한다. 그래서 인자에 따옴표가 글자로 남으면
     * ({@code '"path"'} 형태 — 2026-09-11 v2.5.1 최초 배포본) 원격 셸이 벗긴 이름과 달라져
     * {@code protocol error: filename does not match request} 로 전송이 전부 실패한다.
     *
     * <p>그래서 원격 층은 따옴표가 아니라 <b>역슬래시 이스케이프</b>로 인용한다. 원격 셸은 {@code \ } 를 공백으로 풀고,
     * {@code fnmatch} 도 역슬래시를 이스케이프로 해석하므로 두 쪽이 같은 이름을 본다. 로컬 층은 큰따옴표로 감싸는데,
     * 큰따옴표 안에서 역슬래시가 특별한 경우({@code $ ` " \} 앞)는 {@link #validateRemotePath} 가 그 문자들을 미리 거르므로
     * 생기지 않는다 — 이 메서드도 같은 검사를 다시 돌려 단독 호출 시에도 안전하다.
     */
    static String scpCommandString(TargetServer server, String remotePath, String localPath) {
        validateSshTarget(server);
        validateRemotePath(remotePath);
        return "scp"
                + SSH_COMMON_OPTS
                + " -P " + server.getPort()
                + " " + server.getSshUser() + "@" + server.getHost() + ":\"" + escapeForRemoteShell(remotePath) + "\""
                + " " + shellSingleQuote(localPath);
    }

    /**
     * 원격 셸이 해석할 수 있는 ASCII 문자(공백·작은따옴표·{@code ~}·{@code ^} 등)를 역슬래시로 이스케이프한다.
     * 안전 집합 밖이면 무조건 이스케이프(허용 목록 방식). 비ASCII(한글 파일명)는 셸 특수문자가 아니라 그대로 둔다.
     * 호출 전제: {@link #validateRemotePath} 통과 — {@code $ ` " \} 와 제어문자가 없어야 로컬 큰따옴표 층에서 의미가 바뀌지 않는다.
     */
    static String escapeForRemoteShell(String path) {
        StringBuilder sb = new StringBuilder(path.length() + 8);
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            boolean safe = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || "/._-+:@%,=".indexOf(c) >= 0 || c >= 0x80;
            if (!safe) sb.append('\\');
            sb.append(c);
        }
        return sb.toString();
    }

    /**
     * 로컬 실행 계정이 설정되어 있고 현재 프로세스 계정과 다르면 runuser 로 전환.
     * runuser는 비밀번호 없이 root → 다른 계정으로 전환 가능 (su와 달리 PAM 세션 불필요).
     */
    private String[] wrapWithLocalUser(String command) {
        String localUser = this.sshLocalUser;
        if (localUser != null && !localUser.isEmpty()) {
            String currentUser = System.getProperty("user.name", "");
            if (!localUser.equals(currentUser)) {
                return new String[]{"runuser", "-l", localUser, "-c", command};
            }
        }
        return new String[]{"bash", "-c", command};
    }

    /**
     * 로컬 명령(ssh·scp·tar 를 감싼 {@code runuser -l …}/{@code bash -c …})을 실행한다.
     *
     * <p>보안 조사 S4-006(2026-12-18): 시간 초과 때 부모({@code runuser}/{@code bash})만 죽이면 ssh·scp 가 init 아래로 옮겨 가
     * 계속 돌았다 — 제한을 넘긴 scp 가 앱이 임시 파일을 지운 뒤에도 끝까지 받아 디스크가 보이지 않게 찼다. 지금은 자손부터 죽인다
     * ({@link ProcessTrees#destroyTree}). 인터럽트·예외로 빠져나와도 {@code finally} 가 같은 정리를 한다. 출력 리더는 데몬이다
     * (종전엔 데몬이 아니어서 고아가 파이프를 쥐고 있는 동안 스레드도 남았다).
     */
    ProcessResult executeCommand(String[] cmd, int timeoutSec) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(false);
        Process process = pb.start();
        liveProcesses.add(process);
        try {
            StringBuilder stdout = new StringBuilder();
            ByteArrayOutputStream stderrBuf = new ByteArrayOutputStream();
            Thread outReader = startStdoutReader(process, stdout);
            Thread errReader = startStderrReader(process, stderrBuf);

            boolean finished = process.waitFor(timeoutSec, TimeUnit.SECONDS);
            if (!finished) {
                killProcessTree(process, "command-timeout");
                throw new com.heapdump.analyzer.util.UserFacingException("원격 명령이 " + timeoutSec + "초 안에 끝나지 않았습니다");
            }

            ProcessTrees.joinQuietly(outReader, 5000);
            ProcessTrees.joinQuietly(errReader, 5000);

            return new ProcessResult(process.exitValue(), stdout.toString(), decodeStderr(stderrBuf.toByteArray()));
        } finally {
            if (process.isAlive()) killProcessTree(process, "command-abort");
            liveProcesses.remove(process);
        }
    }

    private static Thread startStdoutReader(Process process, StringBuilder stdout) {
        Thread t = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) stdout.append(line).append("\n");
            } catch (IOException e) {
                logger.debug("[RemoteDump] stdout 읽기 중단(프로세스 종료): {}", e.toString());
            }
        }, "remote-cmd-stdout");
        t.setDaemon(true);
        t.start();
        return t;
    }

    /** stderr 는 raw 바이트로 캡처 후 decodeStderr 로 디코딩 (UTF-8 실패 시 MS949 폴백 — 사내 EUC-KR 배너/에러 대응). */
    private static Thread startStderrReader(Process process, ByteArrayOutputStream stderrBuf) {
        Thread t = new Thread(() -> {
            try (InputStream es = process.getErrorStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = es.read(buf)) != -1) stderrBuf.write(buf, 0, n);
            } catch (IOException e) {
                logger.debug("[RemoteDump] stderr 읽기 중단(프로세스 종료): {}", e.toString());
            }
        }, "remote-cmd-stderr");
        t.setDaemon(true);
        t.start();
        return t;
    }

    /** 자손(ssh·scp·tar)부터 강제 종료한 뒤 부모를 종료하고, 끝났는지 잠깐 확인한다 (S4-006). */
    private void killProcessTree(Process process, String ctx) {
        long kids = ProcessTrees.destroyTree(process, logger, "remote:" + ctx);
        boolean dead = ProcessTrees.awaitExit(process, 3, TimeUnit.SECONDS);
        logger.warn("[RemoteDump] 원격 명령 프로세스 트리 종료 ({}, pid={}, 자손={}개, 종료확인={})",
                ctx, process.pid(), kids, dead);
    }

    /** 앱 종료 때 아직 도는 ssh·scp 를 자손까지 정리한다 (S4-006). */
    @PreDestroy
    public void killLiveProcesses() {
        for (Process p : new ArrayList<>(liveProcesses)) {
            if (p.isAlive()) killProcessTree(p, "shutdown");
        }
    }

    /**
     * SSH/SCP stderr 에서 배너/MOTD 를 제거하고 핵심 에러만 추출 (에러 경로 전용).
     * 배너 판정은 stripBanners 와 동일한 구조적 필터(isBannerLine) 재사용 + 기존 prefix 패턴 보강.
     */
    static String cleanSshError(String stderr) {
        if (stderr == null || stderr.trim().isEmpty()) return "";
        StringBuilder cleaned = new StringBuilder();
        for (String line : stderr.split("\n")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            if (isBannerLine(t)) continue;
            if (t.startsWith("NOTICE") || t.startsWith("SSH Connect")) continue;
            cleaned.append(t).append(" ");
        }
        String result = cleaned.toString().trim();
        // 너무 길면 꼬리를 남긴다 — ssh/scp 의 최종 실패 사유는 마지막 줄이다. 앞을 자르면 배너·경고가 원인을 밀어낸다(2026-09-15)
        if (result.length() > ERROR_MSG_MAX) result = "…" + result.substring(result.length() - ERROR_MSG_MAX);
        return result;
    }

    /** {@link #cleanSshError} 결과 상한(자). 넘으면 앞을 잘라 꼬리를 남긴다. */
    static final int ERROR_MSG_MAX = 300;

    /**
     * sshd 가 SFTP 전용 계정({@code ForceCommand internal-sftp})에 명령 실행이 들어오면 내는 거절 문구의 일부
     * (OpenSSH session.c — {@code "This service allows sftp connections only."}). <b>stdout</b> 으로 나오고 exit 1 이며
     * stderr 는 비어 있다(2026-12-10 로컬 sshd 실측, 함정 98).
     */
    static final String SFTP_ONLY_MARKER = "allows sftp connections only";

    /** 원격 명령이 SFTP 전용 계정이라 거절됐을 때의 errorCode — 연결 테스트·스캔 응답, 스캔 결과 패널 제목. */
    static final String ERR_SFTP_ONLY = "SFTP_ONLY";

    static final String SFTP_ONLY_MESSAGE =
            "SFTP 전용 계정이라 원격 명령을 실행할 수 없습니다 (서버 응답: This service allows sftp connections only.) — "
            + "연결 테스트·스캔은 원격에서 명령(find 등)을 실행하므로 셸 로그인이 되는 SSH 계정이 필요합니다.";

    static boolean isSftpOnly(String stdout, String stderr) {
        return containsIgnoreCase(stdout, SFTP_ONLY_MARKER) || containsIgnoreCase(stderr, SFTP_ONLY_MARKER);
    }

    private static boolean containsIgnoreCase(String s, String needle) {
        return s != null && s.toLowerCase(Locale.ROOT).contains(needle);
    }

    /**
     * 원격 명령 실패 사유 — stderr 를 먼저 보고, 비어 있으면 <b>stdout</b> 을 본다. sshd 의 SFTP 전용 거절 문구와
     * nologin 셸의 {@code This account is currently not available.} 은 stdout 으로 나와, stderr 만 보면 사유가 빈 채
     * 화면·서버 상태·로그에 남는다(함정 98). SFTP 전용이면 원인을 알 수 있는 안내로 바꾼다.
     */
    static String sshFailureReason(int exitCode, String stdout, String stderr) {
        if (isSftpOnly(stdout, stderr)) return SFTP_ONLY_MESSAGE;
        String reason = cleanSshError(stderr);
        if (reason.isEmpty()) reason = cleanSshError(stdout);
        return reason.isEmpty() ? "원격 명령 실행 실패 (exit " + exitCode + ")" : reason;
    }

    /** {@link #sshFailureReason} 짝 — SFTP 전용이면 {@link #ERR_SFTP_ONLY}, 아니면 {@code SSH_ERROR}. */
    static String sshFailureCode(String stdout, String stderr) {
        return isSftpOnly(stdout, stderr) ? ERR_SFTP_ONLY : "SSH_ERROR";
    }

    /** OpenSSH 가 0x80 이상 바이트를 바꾼 8진 이스케이프({@code \200}~{@code \377}). */
    private static final java.util.regex.Pattern SSH_HIGH_OCTAL = java.util.regex.Pattern.compile("\\\\[23][0-7]{2}");

    /**
     * 프로세스 stderr raw 바이트를 문자열로 디코딩. UTF-8 strict 시도 후 실패하면
     * MS949(EUC-KR 상위호환)로 폴백 — 사내 서버의 EUC-KR 로그인 배너/에러 가독 처리.
     * UTF-8 로 읽혔더라도 OpenSSH 8진 이스케이프가 섞여 있으면 {@link #unescapeSshOctal} 로 원문 복원을 시도한다.
     */
    static String decodeStderr(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return "";
        try {                                   // 1) UTF-8 strict
            String text = strict(StandardCharsets.UTF_8, bytes);
            return SSH_HIGH_OCTAL.matcher(text).find() ? unescapeSshOctal(text) : text;
        } catch (CharacterCodingException e) {  // 2) EUC-KR/MS949 폴백
            try {
                return new String(bytes, Charset.forName("MS949"));
            } catch (Exception ex) {
                return new String(bytes, StandardCharsets.UTF_8);
            }
        }
    }

    /**
     * OpenSSH 클라이언트가 자기 출력(로그인 배너 등)에서 유효하지 않은 멀티바이트를 {@code \ooo} 로 바꾼 문자열을 원래 문장으로 되돌린다.
     * ssh 는 우연히 UTF-8 로 읽히는 바이트 쌍은 그대로 통과시키므로({@code \300ΰ} = C0 CE B0 = CP949 "인가") 이스케이프는 바이트로,
     * 나머지 문자는 UTF-8 바이트로 되돌려 바이트열을 재구성한 뒤 UTF-8 → MS949 순으로 <b>strict</b> 디코딩한다.
     * 둘 다 실패하면 원문을 그대로 돌려준다 — 추측으로 고치지 않는다.
     *
     * <p><b>줄 단위</b>로 처리한다 — 같은 stderr 에 원격 명령이 보낸 정상 UTF-8 한글({@code find: …: 허가 거부})이 섞여 오는데,
     * 통째로 MS949 로 읽으면 그 줄이 오히려 깨진다(MS949 는 UTF-8 한글 바이트도 대부분 '유효'하게 읽어 버린다).
     */
    static String unescapeSshOctal(String text) {
        if (text == null || text.indexOf('\\') < 0) return text;
        String[] lines = text.split("\n", -1);
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) sb.append('\n');
            sb.append(unescapeSshOctalLine(lines[i]));
        }
        return sb.toString();
    }

    private static String unescapeSshOctalLine(String line) {
        java.util.regex.Matcher m = SSH_HIGH_OCTAL.matcher(line);
        if (!m.find()) return line;
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(line.length());
        int last = 0;
        do {
            out.writeBytes(line.substring(last, m.start()).getBytes(StandardCharsets.UTF_8));
            out.write(Integer.parseInt(m.group().substring(1), 8));
            last = m.end();
        } while (m.find());
        out.writeBytes(line.substring(last).getBytes(StandardCharsets.UTF_8));
        byte[] raw = out.toByteArray();
        for (Charset cs : new Charset[]{StandardCharsets.UTF_8, Charset.forName("MS949")}) {
            try {
                return strict(cs, raw);
            } catch (CharacterCodingException e) {
                logger.debug("[RemoteDump] ssh octal unescape not {}: {}", cs, e.getMessage());
            }
        }
        return line;
    }

    private static String strict(Charset cs, byte[] bytes) throws CharacterCodingException {
        return cs.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString();
    }

    /**
     * find -printf '%T@|%TY-%Tm-%Td %TH:%TM|%s|%p\n' 출력 1줄 파싱.
     * 반환 맵: filename/path/size/formattedSize/date(정렬가능 "YYYY-MM-DD HH:MM") + mtime(epoch double, 정렬 키).
     */
    private Map<String, Object> parsePrintfLine(String line) {
        String[] parts = line.split("\\|", 4);
        if (parts.length < 4) return null;
        try {
            double mtime = Double.parseDouble(parts[0].trim());
            String date = parts[1];
            long size = Long.parseLong(parts[2].trim());
            String path = parts[3];
            Map<String, Object> info = new HashMap<>();
            info.put("filename", new File(path).getName());
            info.put("path", path);
            info.put("size", size);
            info.put("formattedSize", formatBytes(size));
            info.put("date", date);
            info.put("mtime", mtime);
            return info;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.1f MB", bytes / (1024.0 * 1024));
        return String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }

    static class ProcessResult {
        final int exitCode;
        final String stdout;
        final String stderr;
        ProcessResult(int exitCode, String stdout, String stderr) {
            this.exitCode = exitCode;
            this.stdout = stdout;
            this.stderr = stderr;
        }
    }
}
