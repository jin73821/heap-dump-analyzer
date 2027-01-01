package com.heapdump.analyzer.controller;

import com.heapdump.analyzer.util.PublicErrors;
import java.time.LocalDateTime;
import com.heapdump.analyzer.util.UniqueNames;
import com.heapdump.analyzer.model.entity.SosReportAnalysisEntity;
import com.heapdump.analyzer.parser.sosreport.SosException;
import com.heapdump.analyzer.service.LlmRateLimitService;
import com.heapdump.analyzer.service.SosReportAnalyzerService;
import com.heapdump.analyzer.util.AuthUtil;
import com.heapdump.analyzer.util.DbOutageDetector;
import com.heapdump.analyzer.util.HttpHeaderValues;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.io.IOException;
import java.security.Principal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * sosreport JSON API(2026-12-23). 경로는 {@code /api/sosreport/**} — SecurityConfig 의 일반 규칙(인증 사용자)을 따른다.
 * 분석 시작은 POST 라 {@code STATE_CHANGING_GET_PATHS} 에 넣을 것이 없다.
 *
 * <p>오류 응답은 {@code {success:false, code, error}} 3필드. 감사 로그는 {@code [SosReport] action=… file=… by=} 이고
 * 변경·다운로드·원문 열람·찾기 핸들러는 전부 {@link Principal} 을 받는다({@code FileOpAuditActorTest} 가 검사).
 * sosreport 원문에는 설정 파일·로그가 그대로 들어 있어 <b>누가 무엇을 열었는지</b> 남긴다.
 */
@RestController
public class SosReportApiController {

    private static final Logger logger = LoggerFactory.getLogger(SosReportApiController.class);

    private final SosReportAnalyzerService service;

    public SosReportApiController(SosReportAnalyzerService service) {
        this.service = service;
    }

    private static Map<String, Object> err(String code, String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("success", false);
        m.put("code", code);
        m.put("error", msg);
        return m;
    }

    /** 일부를 지우지 못한 삭제 등 — 문구가 사용자용이다(S6-005). */
    @ExceptionHandler(com.heapdump.analyzer.util.UserFacingException.class)
    public ResponseEntity<Map<String, Object>> userFacing(com.heapdump.analyzer.util.UserFacingException e) {
        logger.warn("[SosReport] action=request-failed — {}", e.getMessage());
        return ResponseEntity.internalServerError().body(err("FAILED", e.getMessage()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> badRequest(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(err("BAD_REQUEST", PublicErrors.only(logger, "요청이 올바르지 않습니다", e)));
    }

    /** 지금은 처리할 수 없는 요청(찾기·원문 요청이 이미 돌고 있음). */
    @ExceptionHandler(SosReportAnalyzerService.BusyException.class)
    public ResponseEntity<Map<String, Object>> busy(SosReportAnalyzerService.BusyException e) {
        return ResponseEntity.status(409).body(err("BUSY", e.getMessage()));
    }

    @ExceptionHandler(SosException.class)
    public ResponseEntity<Map<String, Object>> analysisError(SosException e) {
        int status = switch (e.code()) {
            case "FILE_MISSING", "NO_RESULT", "ENTRY_MISSING" -> 404;
            case "IO_ERROR", "INTERNAL" -> 500;
            default -> 400;
        };
        return ResponseEntity.status(status).body(err(e.code(), e.getMessage()));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> unexpected(Exception e) {
        if (e instanceof ErrorResponse er) {
            int status = er.getStatusCode().value();
            logger.warn("[SosReport] action=request-rejected status={} — {}", status, e.getMessage());
            return ResponseEntity.status(status).body(err(status == 413 ? "TOO_LARGE" : "BAD_REQUEST",
                    status == 413 ? "업로드 크기 상한을 넘는 파일입니다." : "요청을 처리할 수 없습니다 (HTTP " + status + ")"));
        }
        if (DbOutageDetector.isDbOutage(e)) {
            logger.warn("[SosReport] action=request-failed reason=DB_UNAVAILABLE — {}", DbOutageDetector.describe(e));
            Map<String, Object> body = err(DbAwareErrorController.CODE, DbAwareErrorController.MESSAGE);
            body.put("retryAfter", 30);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header("Retry-After", "30").body(body);
        }
        logger.error("[SosReport] action=request-failed — {}", e.toString(), e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(err("INTERNAL", "요청을 처리하는 중 오류가 발생했습니다. 잠시 후 다시 시도하세요."));
    }

    // ── 업로드 ──────────────────────────────────────────────────

    @PostMapping("/api/sosreport/upload")
    public ResponseEntity<Map<String, Object>> upload(@RequestParam("sosReportFile") MultipartFile file, Principal principal) {
        String who = AuthUtil.who(principal);
        if (file == null || file.isEmpty()) {
            logger.warn("[SosReport] action=upload-rejected reason=EMPTY by={}", who);
            return ResponseEntity.badRequest().body(err("EMPTY", "sosreport 파일이 필요합니다."));
        }
        String name = file.getOriginalFilename();
        try {
            SosReportAnalysisEntity e = service.storeUpload(name, file.getSize(), file::transferTo, who);
            logger.info("[SosReport] action=upload file={} size={} by={}", e.getFilename(), e.getFileSize(), who);
            Map<String, Object> ok = new LinkedHashMap<>();
            ok.put("success", true);
            ok.put("filename", e.getFilename());
            ok.put("size", e.getFileSize());
            return ResponseEntity.ok(ok);
        } catch (SosReportAnalyzerService.UploadRejectedException ex) {
            logger.warn("[SosReport] action=upload-rejected file={} reason={} size={} by={}", AuthUtil.logSafe(name), ex.code(), file.getSize(), who);
            Map<String, Object> body = err(ex.code(), ex.getMessage());
            if ("DUPLICATE_NAME".equals(ex.code())) {
                body.put("suggestedName", UniqueNames.timestamped(service.validateFilename(name), LocalDateTime.now(), UniqueNames.inDir(service.dumpFilesDir())));
            }
            return ResponseEntity.status(ex.httpStatus()).body(body);
        } catch (IOException ex) {
            logger.error("[SosReport] action=upload-failed file={} reason=IO_ERROR by={} — {}", AuthUtil.logSafe(name), who, ex.getMessage(), ex);
            return ResponseEntity.internalServerError().body(err("IO_ERROR", PublicErrors.text(logger, "파일 저장 중 오류", ex)));
        }
    }

    // ── 분석 ────────────────────────────────────────────────────

    @PostMapping("/api/sosreport/analyze/{filename:.+}")
    public ResponseEntity<Map<String, Object>> analyze(@PathVariable String filename, Principal principal) {
        String safe = service.validateFilename(filename);
        if (!service.fileOf(safe).isFile()) return ResponseEntity.status(404).body(err("NOT_FOUND", "sosreport 파일이 없습니다: " + safe));
        Optional<SosReportAnalysisEntity> existing = service.find(safe);
        Map<String, Object> ok = new LinkedHashMap<>();
        ok.put("success", true);
        if (existing.isPresent() && SosReportAnalysisEntity.STATUS_SUCCESS.equals(existing.get().getStatus()) && !service.isAnalyzing(safe)) {
            ok.put("status", SosReportAnalysisEntity.STATUS_SUCCESS);
            return ResponseEntity.ok(ok);
        }
        service.submitAnalysis(safe, AuthUtil.who(principal));
        ok.put("status", SosReportAnalysisEntity.STATUS_ANALYZING);
        return ResponseEntity.ok(ok);
    }

    @PostMapping("/api/sosreport/reanalyze/{filename:.+}")
    public ResponseEntity<Map<String, Object>> reanalyze(@PathVariable String filename, Principal principal) {
        String safe = service.validateFilename(filename);
        String who = AuthUtil.who(principal);
        if (!service.fileOf(safe).isFile()) return ResponseEntity.status(404).body(err("NOT_FOUND", "sosreport 파일이 없습니다: " + safe));
        if (service.isAnalyzing(safe)) return ResponseEntity.status(409).body(err("ANALYZING", "이미 분석이 진행 중입니다."));
        logger.info("[SosReport] action=reanalyze file={} by={}", safe, who);
        service.submitAnalysis(safe, who);
        Map<String, Object> ok = new LinkedHashMap<>();
        ok.put("success", true);
        ok.put("status", SosReportAnalysisEntity.STATUS_ANALYZING);
        return ResponseEntity.ok(ok);
    }

    @PostMapping("/api/sosreport/cancel/{filename:.+}")
    public ResponseEntity<Map<String, Object>> cancel(@PathVariable String filename, Principal principal) {
        String safe = service.validateFilename(filename);
        boolean c = service.cancel(safe, AuthUtil.who(principal));
        return ResponseEntity.ok(Map.of("success", true, "cancelled", c));
    }

    @GetMapping("/api/sosreport/{filename:.+}/status")
    public ResponseEntity<Map<String, Object>> status(@PathVariable String filename) {
        String safe = service.validateFilename(filename);
        Map<String, Object> m = service.getStatus(safe);
        m.put("success", true);
        return ResponseEntity.ok(m);
    }

    /** 저장된 결과 JSON 을 그대로 내린다. */
    @GetMapping("/api/sosreport/{filename:.+}/result")
    public ResponseEntity<?> result(@PathVariable String filename) {
        String safe = service.validateFilename(filename);
        Optional<String> json = service.loadResultJson(safe);
        if (json.isEmpty()) return ResponseEntity.status(404).body(err("NO_RESULT", "분석 결과가 없습니다: " + safe));
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(json.get());
    }

    @GetMapping("/api/sosreport/history")
    public ResponseEntity<List<SosReportAnalysisEntity>> history() {
        return ResponseEntity.ok(service.history());
    }

    // ── 파일 ────────────────────────────────────────────────────

    @GetMapping("/api/sosreport/download/{filename:.+}")
    public ResponseEntity<Resource> download(@PathVariable String filename, Principal principal) {
        String safe = service.validateFilename(filename);
        String who = AuthUtil.who(principal);
        File file = service.fileOf(safe);
        if (!file.isFile()) {
            logger.warn("[SosReport] action=download result=FAIL file={} reason=NOT_FOUND by={}", safe, who);
            return ResponseEntity.notFound().build();
        }
        logger.info("[SosReport] action=download file={} size={} by={}", safe, file.length(), who);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, HttpHeaderValues.attachment(safe))   // 함정 71
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .contentLength(file.length())
                .body(new FileSystemResource(file));
    }

    @DeleteMapping("/api/sosreport/{filename:.+}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable String filename,
                                                      @RequestParam(defaultValue = "true") boolean deleteFile,
                                                      Principal principal) {
        String safe = service.validateFilename(filename);
        service.delete(safe, deleteFile, AuthUtil.who(principal));
        return ResponseEntity.ok(Map.of("success", true, "filename", safe));
    }

    // ── 원문 ────────────────────────────────────────────────────

    /** 엔트리 색인(원문 탭의 파일 트리). 저장된 JSON 그대로. */
    @GetMapping("/api/sosreport/{filename:.+}/entries")
    public ResponseEntity<?> entries(@PathVariable String filename) {
        String safe = service.validateFilename(filename);
        Optional<String> json = service.loadIndexJson(safe);
        if (json.isEmpty()) return ResponseEntity.status(404).body(err("NO_RESULT", "분석 결과가 없습니다: " + safe));
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(json.get());
    }

    /** 아카이브 안 파일 한 조각. 경로는 색인에 있는 파일이어야 한다. 처음 여는 요청(offset=0)은 INFO 로 남긴다. */
    @GetMapping("/api/sosreport/{filename:.+}/file")
    public ResponseEntity<Map<String, Object>> file(@PathVariable String filename,
                                                    @RequestParam("path") String path,
                                                    @RequestParam(name = "offset", defaultValue = "0") long offset,
                                                    Principal principal) throws IOException {
        String safe = service.validateFilename(filename);
        String who = AuthUtil.who(principal);
        long t0 = System.currentTimeMillis();
        Map<String, Object> m = new LinkedHashMap<>(service.readFile(safe, path, offset));
        long ms = System.currentTimeMillis() - t0;
        if (offset <= 0) logger.info("[SosReport] action=view-file file={} path={} size={} elapsed={}ms by={}", safe, AuthUtil.logSafe(String.valueOf(m.get("path"))), m.get("size"), ms, who);
        else logger.debug("[SosReport] action=view-file file={} path={} offset={} elapsed={}ms by={}", safe, AuthUtil.logSafe(String.valueOf(m.get("path"))), offset, ms, who);
        m.put("success", true);
        return ResponseEntity.ok(m);
    }

    /** 아카이브 전체에서 문자열 찾기(대소문자 무시, 정규식 아님). 찾은 말은 로그에 남기지 않는다 — 길이만 남긴다. */
    @GetMapping("/api/sosreport/{filename:.+}/search")
    public ResponseEntity<Map<String, Object>> search(@PathVariable String filename,
                                                      @RequestParam("q") String q,
                                                      @RequestParam(name = "scope", defaultValue = "logs") String scope,
                                                      Principal principal) throws IOException {
        String safe = service.validateFilename(filename);
        Map<String, Object> m = new LinkedHashMap<>(service.search(safe, q, scope));
        logger.info("[SosReport] action=search file={} scope={} qlen={} hits={} files={} truncated={} timedOut={} elapsed={}ms by={}",
                safe, m.get("scope"), q == null ? 0 : q.length(), ((List<?>) m.get("hits")).size(), m.get("files"),
                m.get("truncated"), m.get("timedOut"), m.get("elapsedMs"), AuthUtil.who(principal));
        m.put("success", true);
        return ResponseEntity.ok(m);
    }

    // ── AI ──────────────────────────────────────────────────────

    @PostMapping("/api/sosreport/{filename:.+}/ai-analyze")
    public ResponseEntity<Map<String, Object>> aiAnalyze(@PathVariable String filename, Principal principal) {
        String safe = service.validateFilename(filename);
        String who = AuthUtil.who(principal);
        if (!service.isLlmEnabled()) {
            logger.info("[SosReport-AI] action=analyze result=REJECTED file={} reason=LLM_DISABLED by={}", safe, who);
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("success", false);
            e.put("errorCode", "LLM_DISABLED");
            e.put("error", "AI 분석이 비활성화되어 있습니다. 설정에서 LLM 을 활성화하세요.");
            return ResponseEntity.ok(e);
        }
        long t0 = System.currentTimeMillis();
        Map<String, Object> result;
        try {
            result = service.analyzeWithAi(safe);
        } catch (RuntimeException ex) {
            logger.error("[SosReport-AI] action=analyze result=FAIL file={} reason=EXCEPTION elapsed={}ms by={} — {}",
                    safe, System.currentTimeMillis() - t0, who, ex.toString(), ex);
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("success", false);
            e.put("errorCode", "AI_ERROR");
            e.put("error", PublicErrors.text(logger, "AI 분석 중 오류가 발생했습니다", ex));
            return ResponseEntity.ok(e);
        }
        long elapsed = System.currentTimeMillis() - t0;
        boolean success = result != null && Boolean.TRUE.equals(result.get("success"));
        if (result == null) result = new LinkedHashMap<>(Map.of("success", false, "errorCode", "AI_ERROR", "error", "AI 응답이 비어 있습니다."));
        Object dataObj = result.get("data");
        if (success) {
            String severity = dataObj instanceof Map ? String.valueOf(((Map<?, ?>) dataObj).get("severity")) : null;
            logger.info("[SosReport-AI] action=analyze result=OK file={} severity={} elapsed={}ms model={} by={}", safe, severity, elapsed, result.get("model"), who);
            // LLM 응답을 먼저, 서버가 아는 값(model·latencyMs)을 나중에 — 응답이 같은 키로 덮지 못하게(함정 110)
            Map<String, Object> toStore = new LinkedHashMap<>();
            if (dataObj instanceof Map) {
                @SuppressWarnings("unchecked") Map<String, Object> dm = (Map<String, Object>) dataObj;
                toStore.putAll(dm);
            }
            toStore.put("model", result.get("model"));
            toStore.put("latencyMs", result.get("latencyMs"));
            try {
                service.saveAiInsight(SosReportAnalyzerService.insightKey(safe), toStore);
                result.put("saved", true);
                result.put("savedTo", "database");
                if (toStore.get("analysedAt") != null) result.put("analysedAt", toStore.get("analysedAt"));
            } catch (Exception ex) {
                logger.error("[SosReport-AI] action=analyze result=SAVE_FAILED file={} by={} — {}", safe, who, ex.getMessage(), ex);
                result.put("saved", false);
                result.put("saveError", PublicErrors.only(logger, "저장하지 못했습니다", ex));
                result.put("saveErrorCode", "SAVE_FAILED");
            }
        } else {
            logger.warn("[SosReport-AI] action=analyze result=FAIL file={} errorCode={} elapsed={}ms by={}", safe, result.get("errorCode"), elapsed, who);
        }
        return LlmRateLimitService.toResponse(result);
    }

    @GetMapping("/api/sosreport/{filename:.+}/ai-insight")
    public ResponseEntity<Map<String, Object>> getAiInsight(@PathVariable String filename) {
        String safe = service.validateFilename(filename);
        Map<String, Object> insight = service.loadAiInsight(SosReportAnalyzerService.insightKey(safe));
        if (insight == null) return ResponseEntity.ok(Map.of("found", false));
        insight.put("found", true);
        insight.put("savedTo", "database");
        return ResponseEntity.ok(insight);
    }

    @DeleteMapping("/api/sosreport/{filename:.+}/ai-insight")
    public ResponseEntity<Map<String, Object>> deleteAiInsight(@PathVariable String filename, Principal principal) {
        String safe = service.validateFilename(filename);
        boolean deleted = service.deleteAiInsight(SosReportAnalyzerService.insightKey(safe));
        logger.info("[SosReport-AI] action=delete-insight file={} deleted={} by={}", safe, deleted, AuthUtil.who(principal));
        return ResponseEntity.ok(Map.of("success", true, "deleted", deleted));
    }
}
