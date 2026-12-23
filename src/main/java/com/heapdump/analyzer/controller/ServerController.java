package com.heapdump.analyzer.controller;

import com.heapdump.analyzer.model.entity.AnalysisHistoryEntity;
import com.heapdump.analyzer.model.entity.DumpTransferLog;
import com.heapdump.analyzer.model.entity.TargetServer;
import com.heapdump.analyzer.repository.AnalysisHistoryRepository;
import com.heapdump.analyzer.repository.DumpTransferLogRepository;
import com.heapdump.analyzer.repository.TargetServerRepository;
import com.heapdump.analyzer.service.HeapDumpAnalyzerService;
import com.heapdump.analyzer.service.RemoteDumpService;
import com.heapdump.analyzer.util.AuthUtil;
import com.heapdump.analyzer.util.HttpHeaderValues;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.MediaType;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import jakarta.persistence.criteria.Predicate;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

@Controller
public class ServerController {

    private static final Logger logger = LoggerFactory.getLogger(ServerController.class);

    /** 감사 로그용 사용자명 추출 (LeakRuleAdminController 와 동일 패턴). */
    private static String who(Authentication auth) { return auth != null ? auth.getName() : "unknown"; }

    private final TargetServerRepository serverRepository;
    private final RemoteDumpService remoteDumpService;
    private final AnalysisHistoryRepository analysisHistoryRepository;
    private final DumpTransferLogRepository dumpTransferLogRepository;
    private final HeapDumpAnalyzerService analyzerService;

    public ServerController(TargetServerRepository serverRepository,
                            RemoteDumpService remoteDumpService,
                            AnalysisHistoryRepository analysisHistoryRepository,
                            DumpTransferLogRepository dumpTransferLogRepository,
                            HeapDumpAnalyzerService analyzerService) {
        this.serverRepository = serverRepository;
        this.remoteDumpService = remoteDumpService;
        this.analysisHistoryRepository = analysisHistoryRepository;
        this.dumpTransferLogRepository = dumpTransferLogRepository;
        this.analyzerService = analyzerService;
    }

    @GetMapping("/servers")
    public String serversPage(Model model) {
        List<TargetServer> servers = serverRepository.findAll();
        model.addAttribute("servers", servers);
        return "servers";
    }

    @GetMapping("/servers/{id}")
    public String serverDetailPage(@PathVariable Long id, Model model, RedirectAttributes redirectAttributes) {
        Optional<TargetServer> opt = serverRepository.findById(id);
        if (!opt.isPresent()) {
            redirectAttributes.addFlashAttribute("error", "서버를 찾을 수 없습니다: " + id);
            return "redirect:/servers";
        }
        TargetServer server = opt.get();
        List<AnalysisHistoryEntity> histories = analysisHistoryRepository.findByServerIdOrderByAnalyzedAtDesc(server.getId());
        if (histories.size() > 100) histories = histories.subList(0, 100);
        List<DumpTransferLog> transferLogs = dumpTransferLogRepository.findByServerIdOrderByStartedAtDesc(server.getId());
        if (transferLogs.size() > 100) transferLogs = transferLogs.subList(0, 100);

        long analysisSuccess = histories.stream().filter(h -> "SUCCESS".equals(h.getStatus())).count();
        long analysisFailed = histories.stream().filter(h -> "ERROR".equals(h.getStatus())).count();
        long transferSuccess = transferLogs.stream().filter(l -> "SUCCESS".equals(l.getTransferStatus())).count();
        long transferFailed = transferLogs.stream().filter(l -> "FAILED".equals(l.getTransferStatus())).count();

        model.addAttribute("server", server);
        model.addAttribute("histories", histories);
        model.addAttribute("transferLogs", transferLogs);
        model.addAttribute("analysisSuccess", analysisSuccess);
        model.addAttribute("analysisFailed", analysisFailed);
        model.addAttribute("transferSuccess", transferSuccess);
        model.addAttribute("transferFailed", transferFailed);
        return "server-detail";
    }

    @GetMapping("/servers/logs")
    public String serverLogsPage(Model model) {
        // 페이지/KPI 데이터는 클라이언트가 fetch — 여기서는 서버 셀렉트박스용 servers만 SSR
        model.addAttribute("servers", serverRepository.findAll());
        return "server-logs";
    }

    // ── Server CRUD API ──────────────────────────────────

    @PostMapping("/api/servers")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> createServer(@RequestBody Map<String, Object> body,
                                                            Authentication auth) {
        Map<String, Object> result = new HashMap<>();
        try {
            TargetServer server = new TargetServer();
            server.setName((String) body.get("name"));
            server.setHost(trimToNull(body.get("host")));
            server.setPort(body.containsKey("port") ? ((Number) body.get("port")).intValue() : 22);
            server.setSshUser(body.containsKey("sshUser") ? trimToNull(body.get("sshUser")) : "sscuser");
            server.setDumpPath((String) body.get("dumpPath"));
            server.setAutoDetect(body.containsKey("autoDetect") && Boolean.TRUE.equals(body.get("autoDetect")));
            server.setScanIntervalSec(body.containsKey("scanIntervalSec")
                    ? ((Number) body.get("scanIntervalSec")).intValue() : 300);
            if (body.containsKey("scanHeap"))       server.setScanHeap(Boolean.TRUE.equals(body.get("scanHeap")));
            if (body.containsKey("scanCore"))       server.setScanCore(Boolean.TRUE.equals(body.get("scanCore")));
            if (body.containsKey("scanExecutable")) server.setScanExecutable(Boolean.TRUE.equals(body.get("scanExecutable")));
            if (body.containsKey("coreDumpPath"))   server.setCoreDumpPath((String) body.get("coreDumpPath"));
            if (body.containsKey("scanGcLog"))      server.setScanGcLog(Boolean.TRUE.equals(body.get("scanGcLog")));
            if (body.containsKey("gcLogPath"))      server.setGcLogPath((String) body.get("gcLogPath"));
            if (body.containsKey("scanSosReport"))  server.setScanSosReport(Boolean.TRUE.equals(body.get("scanSosReport")));
            if (body.containsKey("sosReportPath"))  server.setSosReportPath((String) body.get("sosReportPath"));
            server.setEnabled(true);
            checkPathColumns(server);
            RemoteDumpService.validateSshTarget(server);
            serverRepository.save(server);
            logger.info("[Server] action=create id={} name='{}' host='{}' port={} sshUser='{}' autoDetect={} scanHeap={} scanCore={} scanGcLog={} by={}",
                    server.getId(), server.getName(), server.getHost(), server.getPort(),
                    server.getSshUser(), server.isAutoDetect(), server.isScanHeap(), server.isScanCore(), server.isScanGcLog(), who(auth));
            result.put("success", true);
            result.put("serverId", server.getId());
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            logger.warn("[Server] action=create FAILED name='{}' host='{}' by={} error={}",
                    body.get("name"), body.get("host"), who(auth), e.getMessage());
            return fail(e);
        }
    }

    /**
     * host·sshUser 입력 정리 — 앞뒤 공백 제거, 빈 값은 null(검증에서 거부).
     * 값 자체는 {@link RemoteDumpService#validateSshTarget} 가 검사한다 — ssh·scp 명령에 따옴표 없이 들어가는 자리다(보안 조사 S1-001).
     */
    static String trimToNull(Object v) {
        if (v == null) return null;
        String t = String.valueOf(v).trim();
        return t.isEmpty() ? null : t;
    }

    /** 경로 컬럼(dump_path·core_dump_path·gc_log_path) 길이 — 엔티티 @Column(length) 와 같다. */
    static final int PATH_COLUMN_MAX = 2500;

    /**
     * 경로 상한을 10개로 늘리며(2026-11-11) 긴 경로 10개면 컬럼 2500자를 넘을 수 있다 — DB 오류 문구 대신 알아볼 수 있는 400 으로 막는다.
     */
    static void checkPathColumns(TargetServer s) {
        String[][] cols = {{"힙덤프 경로", s.getDumpPath()}, {"코어파일 경로", s.getCoreDumpPath()}, {"GC 로그 경로", s.getGcLogPath()},
                {"sosreport 경로", s.getSosReportPath()}};
        for (String[] c : cols) {
            if (c[1] != null && c[1].length() > PATH_COLUMN_MAX) {
                throw new IllegalArgumentException(c[0] + " 전체 길이가 " + PATH_COLUMN_MAX + "자를 넘습니다(" + c[1].length()
                        + "자). 경로 수를 줄이거나 짧은 상위 경로로 지정하세요.");
            }
        }
    }

    @PutMapping("/api/servers/{id}")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> updateServer(@PathVariable Long id,
                                                            @RequestBody Map<String, Object> body,
                                                            Authentication auth) {
        Map<String, Object> result = new HashMap<>();
        try {
            TargetServer server = serverRepository.findById(id)
                    .orElseThrow(() -> new IllegalArgumentException("서버를 찾을 수 없습니다: " + id));
            // 변경 전 값 — 감사 로그 diff 용
            String oldName = server.getName(), oldHost = server.getHost();
            int oldPort = server.getPort();
            boolean oldAuto = server.isAutoDetect(), oldEnabled = server.isEnabled();
            List<String> changed = new ArrayList<>();
            if (body.containsKey("name")) { server.setName((String) body.get("name")); changed.add("name"); }
            if (body.containsKey("host")) { server.setHost(trimToNull(body.get("host"))); changed.add("host"); }
            if (body.containsKey("port")) { server.setPort(((Number) body.get("port")).intValue()); changed.add("port"); }
            if (body.containsKey("sshUser")) { server.setSshUser(trimToNull(body.get("sshUser"))); changed.add("sshUser"); }
            if (body.containsKey("dumpPath")) { server.setDumpPath((String) body.get("dumpPath")); changed.add("dumpPath"); }
            if (body.containsKey("autoDetect")) { server.setAutoDetect(Boolean.TRUE.equals(body.get("autoDetect"))); changed.add("autoDetect"); }
            if (body.containsKey("scanIntervalSec")) { server.setScanIntervalSec(((Number) body.get("scanIntervalSec")).intValue()); changed.add("scanIntervalSec"); }
            if (body.containsKey("enabled")) { server.setEnabled(Boolean.TRUE.equals(body.get("enabled"))); changed.add("enabled"); }
            if (body.containsKey("scanHeap")) { server.setScanHeap(Boolean.TRUE.equals(body.get("scanHeap"))); changed.add("scanHeap"); }
            if (body.containsKey("scanCore")) { server.setScanCore(Boolean.TRUE.equals(body.get("scanCore"))); changed.add("scanCore"); }
            if (body.containsKey("scanExecutable")) { server.setScanExecutable(Boolean.TRUE.equals(body.get("scanExecutable"))); changed.add("scanExecutable"); }
            if (body.containsKey("coreDumpPath")) { server.setCoreDumpPath((String) body.get("coreDumpPath")); changed.add("coreDumpPath"); }
            if (body.containsKey("scanGcLog")) { server.setScanGcLog(Boolean.TRUE.equals(body.get("scanGcLog"))); changed.add("scanGcLog"); }
            if (body.containsKey("gcLogPath")) { server.setGcLogPath((String) body.get("gcLogPath")); changed.add("gcLogPath"); }
            if (body.containsKey("scanSosReport")) { server.setScanSosReport(Boolean.TRUE.equals(body.get("scanSosReport"))); changed.add("scanSosReport"); }
            if (body.containsKey("sosReportPath")) { server.setSosReportPath((String) body.get("sosReportPath")); changed.add("sosReportPath"); }
            checkPathColumns(server);
            RemoteDumpService.validateSshTarget(server);
            serverRepository.save(server);
            logger.info("[Server] action=update id={} name='{}'->'{}' host='{}'->'{}' port={}->{} autoDetect={}->{} enabled={}->{} fields={} by={}",
                    id, oldName, server.getName(), oldHost, server.getHost(), oldPort, server.getPort(),
                    oldAuto, server.isAutoDetect(), oldEnabled, server.isEnabled(), changed, who(auth));
            result.put("success", true);
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            logger.warn("[Server] action=update FAILED id={} by={} error={}", id, who(auth), e.getMessage());
            return fail(e);
        }
    }

    @DeleteMapping("/api/servers/{id}")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> deleteServer(@PathVariable Long id, Authentication auth) {
        Map<String, Object> result = new HashMap<>();
        try {
            // 삭제 전 식별 정보 캡처 (감사 로그용 — 삭제 후엔 조회 불가)
            TargetServer server = serverRepository.findById(id).orElse(null);
            String name = server != null ? server.getName() : "?";
            String host = server != null ? server.getHost() : "?";
            serverRepository.deleteById(id);
            logger.info("[Server] action=delete id={} name='{}' host='{}' existed={} by={}",
                    id, name, host, server != null, who(auth));
            result.put("success", true);
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            logger.warn("[Server] action=delete FAILED id={} by={} error={}", id, who(auth), e.getMessage());
            return fail(e);
        }
    }

    // ── Connection Test ──────────────────────────────────

    @PostMapping("/api/servers/{id}/test")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> testConnection(@PathVariable Long id, Authentication auth) {
        TargetServer server = serverRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("서버를 찾을 수 없습니다: " + id));
        Map<String, Object> result = remoteDumpService.testConnection(server);
        // 종전엔 테스트 결과가 로그에 한 줄도 남지 않았다(2026-12-10) — 실패 사유는 RemoteDumpService 가 같은 시각에 남긴다
        logger.info("[Server] action=test server='{}' host='{}' success={} error={} by={}", server.getName(), server.getHost(),
                result.get("success"), result.getOrDefault("errorCode", "-"), who(auth));
        return ResponseEntity.ok(result);
    }

    // ── Scan & Transfer ──────────────────────────────────

    /**
     * 스캔 대상 파라미터 {@code types=heap,gclog} → 집합(2026-09-16). 파라미터가 없으면 null(서버 설정 전부 — 종전 동작).
     * 알 수 없는 값은 무시하고, 있는데 유효한 값이 하나도 없으면 400 — 조용히 '전부 스캔'으로 떨어지면 선택이 무시된 줄 모른다.
     */
    static Set<String> parseScanTypes(String raw) {
        if (raw == null) return null;
        Set<String> out = new LinkedHashSet<>();
        for (String t : raw.split(",")) {
            String k = t.trim().toLowerCase(Locale.ROOT);
            if (RemoteDumpService.SCAN_TYPES.contains(k)) out.add(k);
        }
        if (out.isEmpty()) throw new IllegalArgumentException("스캔할 대상을 하나 이상 선택하세요.");
        return out;
    }

    @PostMapping("/api/servers/{id}/scan")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> scanServer(@PathVariable Long id,
                                                          @RequestParam(value = "types", required = false) String types,
                                                          Authentication auth) {
        Map<String, Object> result = new HashMap<>();
        try {
            Set<String> selected = parseScanTypes(types);
            TargetServer server = serverRepository.findById(id)
                    .orElseThrow(() -> new IllegalArgumentException("서버를 찾을 수 없습니다: " + id));
            Map<String, Object> scanResult = remoteDumpService.scanRemoteDumpsWithStatus(server, selected);
            logger.info("[Server] action=scan server='{}' types={} count={} error={} by={}", server.getName(),
                    selected == null ? "all" : selected, scanResult.getOrDefault("count", 0),
                    scanResult.getOrDefault("errorCode", "-"), who(auth));
            result.put("types", selected == null ? RemoteDumpService.SCAN_TYPES : selected);
            result.put("success", !scanResult.containsKey("error"));
            result.put("files", scanResult.getOrDefault("files", java.util.Collections.emptyList()));
            result.put("count", scanResult.getOrDefault("count", 0));
            if (scanResult.containsKey("error")) {
                result.put("error", scanResult.get("error"));
            }
            if (scanResult.containsKey("errorCode")) {
                result.put("errorCode", scanResult.get("errorCode"));
            }
            if (scanResult.containsKey("dumpPath")) {
                result.put("dumpPath", scanResult.get("dumpPath"));
            }
            // 일부 경로만 실패한 경우의 경로별 오류 — 화면이 '일부 경로 스캔 실패' 배너로 보여준다(종전엔 전달 누락).
            if (scanResult.containsKey("pathErrors")) {
                result.put("pathErrors", scanResult.get("pathErrors"));
            }
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            return fail(e);
        }
    }

    @PostMapping("/api/servers/{id}/transfer")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> transferFile(@PathVariable Long id,
                                                            @RequestBody Map<String, String> body,
                                                            Authentication auth) {
        Map<String, Object> result = new HashMap<>();
        String by = who(auth);
        try {
            TargetServer server = serverRepository.findById(id)
                    .orElseThrow(() -> new IllegalArgumentException("서버를 찾을 수 없습니다: " + id));
            String remotePath = body.get("remotePath");
            String fileType = body.getOrDefault("fileType", "heap");
            logger.info("[Transfer] action=transfer-start server='{}' remotePath={} type={} by={}", server.getName(), remotePath, fileType, by);
            DumpTransferLog log = remoteDumpService.transferFile(server, remotePath, fileType);
            logger.info("[Transfer] action=transfer-done server='{}' remotePath={} file={} status={} size={} by={}",
                    server.getName(), remotePath, log.getFilename(), log.getTransferStatus(), log.getFileSize(), by);
            result.put("success", "SUCCESS".equals(log.getTransferStatus()));
            result.put("filename", log.getFilename());
            result.put("status", log.getTransferStatus());
            if (log.getErrorMessage() != null) result.put("message", log.getErrorMessage());
            if (log.getJvmInfo() != null) result.put("jvm", com.heapdump.analyzer.service.JvmHeapInfoService.summaryForClient(log.getJvmInfo()));
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            logger.warn("[Transfer] action=transfer FAILED serverId={} remotePath={} by={} — {}", id, body.get("remotePath"), by, e.getMessage());
            return fail(e);
        }
    }

    /**
     * SSE 전송 — SCP 진행 중 500ms마다 progress 이벤트, 완료 시 done 이벤트.
     * EventSource 호환성을 위해 GET. CSRF 면제 영역(/api/**).
     */
    @GetMapping(value = "/api/servers/{id}/transfer/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public org.springframework.web.servlet.mvc.method.annotation.SseEmitter transferStream(
            @PathVariable Long id, @RequestParam("remotePath") String remotePath,
            @RequestParam(value = "fileType", defaultValue = "heap") String fileType,
            @RequestParam(value = "pairCore", required = false) String pairCore,
            Authentication auth) {
        // 전송은 별도 스레드에서 끝나므로 요청 스레드에서 수행자를 잡아 둔다
        final String by = who(auth);
        // 11분 — SCP timeout(10분)보다 약간 길게
        org.springframework.web.servlet.mvc.method.annotation.SseEmitter emitter =
                new org.springframework.web.servlet.mvc.method.annotation.SseEmitter(11L * 60 * 1000);

        TargetServer server = serverRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("서버를 찾을 수 없습니다: " + id));

        // 코어 실행파일(coreexec) 전송 — 페어링 대상 코어가 로컬에 있어야 함.
        // 원본 실행파일명을 그대로 유지(과거: "{coreLocal}.exec" 로 강제 변경)하고,
        // 코어-실행파일 연결은 전송 성공 후 페어링 맵(loadCoreExecPairings)에 명시적으로 저장한다.
        final String coreLocalForPair;
        if ("coreexec".equals(fileType)) {
            String coreLocal = remoteDumpService.findTransferredCoreLocalName(server, pairCore);
            if (coreLocal == null) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("success", false);
                err.put("message", "실행파일을 페어링할 코어파일이 로컬에 없습니다. 코어파일을 먼저 전송하세요.");
                try {
                    emitter.send(org.springframework.web.servlet.mvc.method.annotation.SseEmitter
                            .event().name("done").data(err));
                } catch (Exception sendErr) {
                    logger.debug("[Server] 전송 SSE done 이벤트 전송 실패(클라이언트 disconnect 추정): {}", sendErr.toString());
                }
                emitter.complete();
                return emitter;
            }
            coreLocalForPair = coreLocal;
        } else {
            coreLocalForPair = null;
        }
        // 원본명 유지 — targetFilename 미지정(null) → RemoteDumpService 가 원격 원본명을 그대로 사용.
        final String targetFilename = null;
        logger.info("[Transfer] action=transfer-start server='{}' remotePath={} type={} by={}", server.getName(), remotePath, fileType, by);

        Thread worker = new Thread(() -> {
            try {
                DumpTransferLog log = remoteDumpService.transferFile(server, remotePath, fileType, targetFilename, (bytes, total) -> {
                    Map<String, Object> p = new LinkedHashMap<>();
                    p.put("bytes", bytes);
                    p.put("total", total);
                    try {
                        emitter.send(org.springframework.web.servlet.mvc.method.annotation.SseEmitter
                                .event().name("progress").data(p));
                    } catch (Exception sendErr) {
                        logger.debug("[Server] 전송 SSE progress 전송 실패(클라이언트 disconnect 추정): {}", sendErr.toString());
                    }
                });
                // coreexec 전송 성공 시 코어-실행파일 페어링을 명시적으로 저장(원본명 유지).
                if (coreLocalForPair != null && "SUCCESS".equals(log.getTransferStatus())) {
                    try {
                        analyzerService.saveCoreExecPairing(coreLocalForPair, log.getFilename());
                        logger.info("[FilePair] action=pair source=coreexec-transfer core={} exec={} by={}",
                                coreLocalForPair, log.getFilename(), by);
                    } catch (Exception e) {
                        logger.warn("[FilePair] core-exec 페어링 저장 실패: core={} exec={} — {}",
                                coreLocalForPair, log.getFilename(), e.getMessage());
                    }
                }
                logger.info("[Transfer] action=transfer-done server='{}' remotePath={} file={} status={} size={} by={}",
                        server.getName(), remotePath, log.getFilename(), log.getTransferStatus(), log.getFileSize(), by);
                Map<String, Object> done = new LinkedHashMap<>();
                done.put("success", "SUCCESS".equals(log.getTransferStatus()));
                done.put("filename", log.getFilename());
                done.put("status", log.getTransferStatus());
                done.put("fileSize", log.getFileSize());
                if (log.getErrorMessage() != null) done.put("message", log.getErrorMessage());
                // 전송 직후 수집한 JVM 힙 설정 요약(값·개수만) — 완료 라벨에 표시
                if (log.getJvmInfo() != null) done.put("jvm", com.heapdump.analyzer.service.JvmHeapInfoService.summaryForClient(log.getJvmInfo()));
                try {
                    emitter.send(org.springframework.web.servlet.mvc.method.annotation.SseEmitter
                            .event().name("done").data(done));
                } catch (Exception sendErr) {
                    logger.debug("[Server] 전송 SSE done 이벤트 전송 실패(클라이언트 disconnect 추정): {}", sendErr.toString());
                }
                emitter.complete();
            } catch (Exception e) {
                logger.warn("[Transfer] action=transfer FAILED server='{}' remotePath={} by={} — {}", server.getName(), remotePath, by, e.getMessage());
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("success", false);
                err.put("message", e.getMessage() != null ? e.getMessage() : "전송 오류");
                try {
                    emitter.send(org.springframework.web.servlet.mvc.method.annotation.SseEmitter
                            .event().name("done").data(err));
                } catch (Exception sendErr) {
                    logger.debug("[Server] 전송 SSE done 이벤트 전송 실패(클라이언트 disconnect 추정): {}", sendErr.toString());
                }
                emitter.complete();
            }
        }, "transfer-stream-" + id);
        worker.setDaemon(true);
        worker.start();
        return emitter;
    }

    @GetMapping("/api/servers/{id}/transfers")
    @ResponseBody
    public ResponseEntity<List<DumpTransferLog>> getTransferLogs(@PathVariable Long id) {
        return ResponseEntity.ok(remoteDumpService.getTransferLogs(id));
    }

    // ── Transfer Logs 페이지: 서버 사이드 페이지네이션 + 검색 + 필터 + Export ──

    private static final DateTimeFormatter LOG_TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int EXPORT_CAP = 50_000;

    @GetMapping("/api/servers/transfers")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> listTransferLogs(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(defaultValue = "startedAt,desc") String sort,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Long serverId,
            @RequestParam(required = false) String dateFrom,
            @RequestParam(required = false) String dateTo) {

        size = Math.max(1, Math.min(100, size));
        page = Math.max(0, page);

        Pageable pageable = PageRequest.of(page, size, parseSort(sort));
        Specification<DumpTransferLog> spec = buildSpec(q, status, serverId, dateFrom, dateTo);

        Page<DumpTransferLog> result = dumpTransferLogRepository.findAll(spec, pageable);
        Map<Long, String> serverNames = buildServerNames();

        List<TransferLogItem> items = result.getContent().stream()
                .map(l -> toItem(l, serverNames))
                .collect(Collectors.toList());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("content", items);
        body.put("totalElements", result.getTotalElements());
        body.put("totalPages", result.getTotalPages());
        body.put("number", result.getNumber());
        body.put("size", result.getSize());
        return ResponseEntity.ok(body);
    }

    @GetMapping("/api/servers/transfers/stats")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> transferStats(
            @RequestParam(required = false) String q,
            @RequestParam(required = false) Long serverId,
            @RequestParam(required = false) String dateFrom,
            @RequestParam(required = false) String dateTo) {
        // KPI는 status 필터 무시 — Total/Success/Failed 비교 의미 유지. q + serverId + 기간만 적용.
        Specification<DumpTransferLog> spec = buildSpec(q, null, serverId, dateFrom, dateTo);
        long total = dumpTransferLogRepository.count(spec);
        long success = dumpTransferLogRepository.count(spec.and(statusEquals("SUCCESS")));
        long failed = dumpTransferLogRepository.count(spec.and(statusEquals("FAILED")));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("total", total);
        body.put("success", success);
        body.put("failed", failed);
        return ResponseEntity.ok(body);
    }

    @GetMapping("/api/servers/transfers/export")
    public ResponseEntity<String> exportTransferLogs(
            @RequestParam(defaultValue = "csv") String format,
            @RequestParam(defaultValue = "startedAt,desc") String sort,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Long serverId,
            @RequestParam(required = false) String dateFrom,
            @RequestParam(required = false) String dateTo) {

        Pageable pageable = PageRequest.of(0, EXPORT_CAP, parseSort(sort));
        Specification<DumpTransferLog> spec = buildSpec(q, status, serverId, dateFrom, dateTo);
        Page<DumpTransferLog> page = dumpTransferLogRepository.findAll(spec, pageable);
        Map<Long, String> serverNames = buildServerNames();

        List<TransferLogItem> items = page.getContent().stream()
                .map(l -> toItem(l, serverNames))
                .collect(Collectors.toList());

        String ts = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(LocalDateTime.now());
        boolean truncated = page.getTotalElements() > EXPORT_CAP;

        HttpHeaders headers = new HttpHeaders();
        if (truncated) headers.add("X-Truncated", "true");

        String body;
        if ("json".equalsIgnoreCase(format)) {
            body = renderJson(items);
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.set(HttpHeaders.CONTENT_DISPOSITION, HttpHeaderValues.attachment("transfer-logs-" + ts + ".json"));
        } else {
            body = renderCsv(items);
            headers.setContentType(MediaType.parseMediaType("text/csv; charset=UTF-8"));
            headers.set(HttpHeaders.CONTENT_DISPOSITION, HttpHeaderValues.attachment("transfer-logs-" + ts + ".csv"));
        }
        return new ResponseEntity<>(body, headers, org.springframework.http.HttpStatus.OK);
    }

    // ── Helpers ──────────────────────────────────────────

    private Sort parseSort(String sortParam) {
        // "startedAt,desc" / "fileSize,asc" 형태. 잘못된 입력은 기본값으로 폴백
        if (sortParam == null || sortParam.isEmpty()) {
            return Sort.by(Sort.Direction.DESC, "startedAt");
        }
        String[] parts = sortParam.split(",");
        String field = parts[0].trim();
        if (!isAllowedSortField(field)) field = "startedAt";
        Sort.Direction dir = Sort.Direction.DESC;
        if (parts.length > 1 && "asc".equalsIgnoreCase(parts[1].trim())) {
            dir = Sort.Direction.ASC;
        }
        return Sort.by(dir, field);
    }

    private boolean isAllowedSortField(String field) {
        // 클라이언트가 임의 필드로 정렬 못 하도록 화이트리스트
        switch (field) {
            case "id": case "filename": case "fileSize": case "fileType":
            case "transferStatus": case "startedAt": case "completedAt":
                return true;
            default:
                return false;
        }
    }

    private Specification<DumpTransferLog> buildSpec(String q, String status, Long serverId,
                                                     String dateFrom, String dateTo) {
        LocalDateTime fromTs = parseDateBoundary(dateFrom, false);
        LocalDateTime toTs = parseDateBoundary(dateTo, true); // exclusive upper (다음 날 00:00)
        return (root, query, cb) -> {
            List<Predicate> preds = new ArrayList<>();
            if (q != null && !q.trim().isEmpty()) {
                String like = "%" + q.trim().toLowerCase() + "%";
                preds.add(cb.or(
                        cb.like(cb.lower(root.get("filename")), like),
                        cb.like(cb.lower(cb.coalesce(root.get("remotePath"), "")), like),
                        cb.like(cb.lower(cb.coalesce(root.get("errorMessage"), "")), like)
                ));
            }
            if (status != null && !status.isEmpty()) {
                preds.add(cb.equal(root.get("transferStatus"), status));
            }
            if (serverId != null) {
                preds.add(cb.equal(root.get("serverId"), serverId));
            }
            if (fromTs != null) {
                preds.add(cb.greaterThanOrEqualTo(root.get("startedAt"), fromTs));
            }
            if (toTs != null) {
                preds.add(cb.lessThan(root.get("startedAt"), toTs));
            }
            return preds.isEmpty() ? cb.conjunction() : cb.and(preds.toArray(new Predicate[0]));
        };
    }

    /** yyyy-MM-dd → LocalDateTime. endExclusive=true 면 다음 날 00:00 (종료일 포함 효과). 잘못된 입력은 null. */
    private LocalDateTime parseDateBoundary(String iso, boolean endExclusive) {
        if (iso == null || iso.trim().isEmpty()) return null;
        try {
            String[] p = iso.trim().split("-");
            if (p.length != 3) return null;
            LocalDateTime d = LocalDateTime.of(
                    Integer.parseInt(p[0]),
                    Integer.parseInt(p[1]),
                    Integer.parseInt(p[2]),
                    0, 0, 0);
            return endExclusive ? d.plusDays(1) : d;
        } catch (Exception e) {
            return null;
        }
    }

    private Specification<DumpTransferLog> statusEquals(String status) {
        return (root, query, cb) -> cb.equal(root.get("transferStatus"), status);
    }

    private Map<Long, String> buildServerNames() {
        return serverRepository.findAll().stream()
                .collect(Collectors.toMap(TargetServer::getId, TargetServer::getName, (a, b) -> a));
    }

    private TransferLogItem toItem(DumpTransferLog l, Map<Long, String> serverNames) {
        TransferLogItem t = new TransferLogItem();
        t.id = l.getId();
        t.serverId = l.getServerId();
        t.serverName = serverNames.getOrDefault(l.getServerId(), "(삭제된 서버 #" + l.getServerId() + ")");
        t.filename = l.getFilename();
        t.remotePath = l.getRemotePath();
        t.fileType = l.getFileType() == null ? "heap" : l.getFileType();
        t.transferStatus = l.getTransferStatus();
        t.fileSize = l.getFileSize();
        t.formattedSize = formatBytes(l.getFileSize());
        t.startedAt = l.getStartedAt() != null ? l.getStartedAt().format(LOG_TS_FMT) : null;
        t.startedAtMillis = l.getStartedAt() != null
                ? l.getStartedAt().atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli() : 0L;
        t.completedAt = l.getCompletedAt() != null ? l.getCompletedAt().format(LOG_TS_FMT) : null;
        if (l.getStartedAt() != null && l.getCompletedAt() != null) {
            long ms = Duration.between(l.getStartedAt(), l.getCompletedAt()).toMillis();
            t.durationMs = ms;
            t.formattedDuration = formatDuration(ms);
        } else if ("IN_PROGRESS".equals(l.getTransferStatus())) {
            t.durationMs = null;
            t.formattedDuration = "진행 중";
        } else {
            t.durationMs = null;
            t.formattedDuration = "-";
        }
        t.errorMessage = l.getErrorMessage();
        return t;
    }

    private static String formatBytes(Long bytes) {
        if (bytes == null) return "-";
        double b = bytes.doubleValue();
        if (b < 1024) return bytes + " B";
        if (b < 1024 * 1024) return String.format("%.1f KB", b / 1024);
        if (b < 1024 * 1024 * 1024) return String.format("%.1f MB", b / (1024 * 1024));
        return String.format("%.2f GB", b / (1024 * 1024 * 1024));
    }

    private static String formatDuration(long ms) {
        if (ms < 1000) return ms + "ms";
        long s = ms / 1000;
        if (s < 60) return s + "초";
        long m = s / 60; long rs = s % 60;
        if (m < 60) return rs == 0 ? m + "분" : (m + "분 " + rs + "초");
        long h = m / 60; long rm = m % 60;
        return rm == 0 ? h + "시간" : (h + "시간 " + rm + "분");
    }

    // ── Export rendering ─────────────────────────────────

    private String renderCsv(List<TransferLogItem> items) {
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        pw.println("id,serverId,serverName,filename,remotePath,transferStatus,fileSize,startedAt,completedAt,durationMs,errorMessage");
        for (TransferLogItem t : items) {
            pw.println(String.join(",",
                    csvCell(t.id),
                    csvCell(t.serverId),
                    csvCell(t.serverName),
                    csvCell(t.filename),
                    csvCell(t.remotePath),
                    csvCell(t.transferStatus),
                    csvCell(t.fileSize),
                    csvCell(t.startedAt),
                    csvCell(t.completedAt),
                    csvCell(t.durationMs),
                    csvCell(t.errorMessage)));
        }
        pw.flush();
        return sw.toString();
    }

    /**
     * RFC 4180 이스케이프 + 엑셀 수식 중화. 규칙은 {@link com.heapdump.analyzer.util.CsvCodec#spreadsheetCell} 단일 출처에 있다.
     * 보안 조사 S3-014: 서버 이름(USER 입력)·원격 파일명·경로·ssh 오류 문구가 {@code =HYPERLINK(…)} 같은 수식으로 열렸다.
     */
    static String csvCell(Object v) {
        return com.heapdump.analyzer.util.CsvCodec.spreadsheetCell(v);
    }

    private String renderJson(List<TransferLogItem> items) {
        try {
            return new tools.jackson.databind.ObjectMapper()
                    .writerWithDefaultPrettyPrinter()
                    .writeValueAsString(items);
        } catch (Exception e) {
            return "[]";
        }
    }

    // ── Inner DTO ────────────────────────────────────────
    public static class TransferLogItem {
        public Long id;
        public Long serverId;
        public String serverName;
        public String filename;
        public String remotePath;
        /** heap(null 포함) / core / coreexec / gclog */
        public String fileType;
        public String transferStatus;
        public Long fileSize;
        public String formattedSize;
        public String startedAt;
        public Long startedAtMillis;
        public String completedAt;
        public Long durationMs;
        public String formattedDuration;
        public String errorMessage;
    }

    // ── 공통 헬퍼 ─────────────────────────────────────────

    /** catch(Exception) 공통 실패 응답 — {success:false, message} + 400. */
    private static ResponseEntity<Map<String, Object>> fail(Exception e) {
        Map<String, Object> result = new HashMap<>();
        result.put("success", false);
        result.put("message", e.getMessage());
        return ResponseEntity.badRequest().body(result);
    }

    /** 단일 키 설정 조회 응답 — {key: value}. */
    private static ResponseEntity<Map<String, Object>> settingResponse(String key, Object value) {
        Map<String, Object> result = new HashMap<>();
        result.put(key, value);
        return ResponseEntity.ok(result);
    }

    /** 단일 키 설정 변경 — apply 후 persistRuntimeSettings, {success:true, persisted, key: readBack}(S6-003). */
    private ResponseEntity<Map<String, Object>> applySetting(String key, Runnable apply,
                                                             java.util.function.Supplier<Object> readBack) {
        try {
            apply.run();
            boolean persisted = analyzerService.persistRuntimeSettings();
            Map<String, Object> result = new HashMap<>();
            result.put("success", true);
            com.heapdump.analyzer.util.PersistOutcome.put(result, persisted);
            result.put(key, readBack.get());
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            return fail(e);
        }
    }

    // ── Scan interval ────────────────────────────────────

    @GetMapping("/api/servers/scan-interval")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> getScanInterval() {
        return settingResponse("intervalSec", remoteDumpService.getScanIntervalSec());
    }

    @PostMapping("/api/servers/scan-interval")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> setScanInterval(@RequestBody Map<String, Object> body, Authentication auth) {
        ResponseEntity<Map<String, Object>> res = applySetting("intervalSec",
                () -> remoteDumpService.setScanIntervalSec(((Number) body.get("intervalSec")).intValue()),
                remoteDumpService::getScanIntervalSec);
        // value 는 적용 후 서비스에서 다시 읽은 값(실패면 이전 값 그대로)
        logger.info("[Server] action=scan-interval value={}s ok={} by={}",
                remoteDumpService.getScanIntervalSec(), res.getStatusCode().is2xxSuccessful(), who(auth));
        return res;
    }

    // ── SCP temp dir ─────────────────────────────────────

    @GetMapping("/api/servers/scp-temp-dir")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> getScpTempDir() {
        return settingResponse("tempDir", remoteDumpService.getScpTempDir());
    }

    @PostMapping("/api/servers/scp-temp-dir")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> setScpTempDir(@RequestBody Map<String, String> body, Authentication auth) {
        ResponseEntity<Map<String, Object>> res = applySetting("tempDir",
                () -> remoteDumpService.setScpTempDir(body.getOrDefault("tempDir", "/tmp")),
                remoteDumpService::getScpTempDir);
        // 거부된 값은 남기지 않는다(셸 문자열 자리라 무엇을 넣으려 했는지는 ok=false 로 충분) — 적용된 값만
        logger.info("[Server] action=scp-temp-dir value={} ok={} by={}",
                AuthUtil.logSafe(remoteDumpService.getScpTempDir()), res.getStatusCode().is2xxSuccessful(), who(auth));
        return res;
    }

    // ── SSH local user ────────────────────────────────────

    @GetMapping("/api/servers/ssh-local-user")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> getSshLocalUser() {
        return settingResponse("localUser", remoteDumpService.getSshLocalUser());
    }

    @PostMapping("/api/servers/ssh-local-user")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> setSshLocalUser(@RequestBody Map<String, String> body, Authentication auth) {
        ResponseEntity<Map<String, Object>> res = applySetting("localUser",
                () -> remoteDumpService.setSshLocalUser(body.getOrDefault("localUser", "")),
                remoteDumpService::getSshLocalUser);
        logger.info("[Server] action=ssh-local-user value={} ok={} by={}",
                AuthUtil.logSafe(remoteDumpService.getSshLocalUser()), res.getStatusCode().is2xxSuccessful(), who(auth));
        return res;
    }

    // ── Local public key ─────────────────────────────────

    @GetMapping("/api/servers/local-pubkey")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> getLocalPubkey() {
        Map<String, Object> result = new HashMap<>();
        // 앱을 기동한 OS 계정의 퍼블릭키를 반환 (Settings의 SSH 로컬 유저와는 무관)
        String localUser = System.getProperty("user.name", "");
        result.put("localUser", localUser);

        // shell injection 방지: 알파벳/숫자/하이픈/밑줄만 허용
        if (!localUser.matches("^[a-zA-Z0-9_-]+$")) {
            logger.warn("[LocalPubkey] 유효하지 않은 사용자명 (user.name='{}')", localUser);
            result.put("found", false);
            result.put("message", "유효하지 않은 사용자명입니다.");
            return ResponseEntity.ok(result);
        }

        String[] keyFiles = {"id_ed25519.pub", "id_rsa.pub", "id_ecdsa.pub", "id_dsa.pub"};
        try {
            // 홈 디렉토리 확인 — shell tilde expansion 활용
            ProcessBuilder pb = new ProcessBuilder("bash", "-c", "echo ~" + localUser);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String homeDir = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            boolean exited = p.waitFor(5, TimeUnit.SECONDS);
            if (!exited) {
                p.destroy();
                logger.warn("[LocalPubkey] 홈 디렉토리 확인 타임아웃 (user='{}')", localUser);
                result.put("found", false);
                result.put("message", "홈 디렉토리 확인 중 타임아웃이 발생했습니다.");
                return ResponseEntity.ok(result);
            }

            if (homeDir.isEmpty() || homeDir.startsWith("~")) {
                logger.warn("[LocalPubkey] 홈 디렉토리 확인 실패 (user='{}', output='{}')", localUser, homeDir);
                result.put("found", false);
                result.put("message", "홈 디렉토리를 확인할 수 없습니다: " + localUser);
                return ResponseEntity.ok(result);
            }

            for (String keyFile : keyFiles) {
                java.io.File f = new java.io.File(homeDir + "/.ssh/" + keyFile);
                if (f.exists() && f.isFile() && f.canRead()) {
                    String pubkey = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
                    logger.debug("[LocalPubkey] 퍼블릭키 조회 성공 (user='{}', file='{}')", localUser, f.getAbsolutePath());
                    result.put("found", true);
                    result.put("pubkey", pubkey);
                    result.put("keyFile", f.getAbsolutePath());
                    return ResponseEntity.ok(result);
                }
            }
            logger.warn("[LocalPubkey] 퍼블릭키 파일 없음 (user='{}', sshDir='{}/.ssh/')", localUser, homeDir);
            result.put("found", false);
            result.put("message", homeDir + "/.ssh/ 에서 퍼블릭키 파일을 찾을 수 없습니다.");
        } catch (Exception e) {
            String errMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            logger.warn("[LocalPubkey] 퍼블릭키 조회 중 예외 발생 (user='{}'): {}", localUser, errMsg, e);
            result.put("found", false);
            result.put("message", "퍼블릭키 조회 실패: " + errMsg);
        }
        return ResponseEntity.ok(result);
    }

    // ── Auto-scan errors ─────────────────────────────────

    @GetMapping("/api/servers/scan-errors")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> getScanErrors() {
        Map<String, Object> result = new HashMap<>();
        result.put("errors", remoteDumpService.getLastAutoScanErrors());
        return ResponseEntity.ok(result);
    }
}
