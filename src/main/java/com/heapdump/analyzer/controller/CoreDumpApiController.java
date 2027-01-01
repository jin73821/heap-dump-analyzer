package com.heapdump.analyzer.controller;

import com.heapdump.analyzer.util.PublicErrors;
import java.time.LocalDateTime;
import com.heapdump.analyzer.util.UniqueNames;
import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.model.CoreDumpAnalysisResult;
import com.heapdump.analyzer.model.entity.CoreDumpAnalysisEntity;
import com.heapdump.analyzer.model.entity.TargetServer;
import com.heapdump.analyzer.service.CoreDumpAnalyzerService;
import com.heapdump.analyzer.service.CoreDumpPdfReportService;
import com.heapdump.analyzer.service.CoreDumpSysrootService;
import com.heapdump.analyzer.util.AuthUtil;
import com.heapdump.analyzer.util.FormatUtils;
import com.heapdump.analyzer.util.HttpHeaderValues;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.Principal;
import java.util.*;
import java.util.concurrent.Future;

@RestController
public class CoreDumpApiController {

    private static final Logger logger = LoggerFactory.getLogger(CoreDumpApiController.class);

    private final CoreDumpAnalyzerService analyzerService;
    private final CoreDumpSysrootService sysrootService;
    private final CoreDumpPdfReportService pdfReportService;
    private final HeapDumpConfig config;

    public CoreDumpApiController(CoreDumpAnalyzerService analyzerService,
                                 CoreDumpSysrootService sysrootService,
                                 CoreDumpPdfReportService pdfReportService,
                                 HeapDumpConfig config) {
        this.analyzerService = analyzerService;
        this.sysrootService = sysrootService;
        this.pdfReportService = pdfReportService;
        this.config = config;
    }

    // ── 업로드 ────────────────────────────────────────────────────

    @PostMapping("/api/core-dump/upload")
    public ResponseEntity<Map<String, Object>> upload(
            @RequestParam("coreFile") MultipartFile coreFile,
            @RequestParam(value = "execFile", required = false) MultipartFile execFile,
            Principal principal) {

        if (coreFile == null || coreFile.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("status", "error",
                    "message", "코어 덤프 파일이 필요합니다."));
        }

        String originalName = coreFile.getOriginalFilename();
        String who = principal != null ? principal.getName() : "unknown";
        String safe;
        try {
            safe = analyzerService.validateCoreDumpFilename(originalName);
        } catch (IllegalArgumentException e) {
            logger.warn("[CoreDump] 파일명 검증 실패: originalName='{}', reason='{}', by={}",
                    AuthUtil.logSafe(originalName), e.getMessage(), who);
            return ResponseEntity.badRequest().body(Map.of("status", "error",
                    "message", e.getMessage()));
        }

        // 실행 파일 이름은 저장 전에 검사한다 — 종전엔 try 안에서 검사해 잘못된 이름이 500 으로 나갔다
        boolean hasExec = execFile != null && !execFile.isEmpty();
        String safeExec = null;
        if (hasExec) {
            String origExec = execFile.getOriginalFilename();
            try {
                safeExec = (origExec != null && !origExec.isBlank())
                        ? analyzerService.validateCoreDumpFilename(origExec)
                        : safe + ".exec";
                if (safeExec.equals(safe))
                    throw new IllegalArgumentException("실행 파일 이름이 코어 덤프 이름과 같습니다: " + safeExec);
            } catch (IllegalArgumentException e) {
                logger.warn("[CoreDump] action=upload result=REJECTED filename={} reason='{}' by={}",
                        safe, e.getMessage(), who);
                return ResponseEntity.badRequest().body(Map.of("status", "error", "message", e.getMessage()));
            }
        }

        // S3-009: 같은 이름의 코어는 덮어쓰지 않는다(종전엔 경고 로그만 남기고 덮어써 옛 DB 행·분석 결과가 새 파일에 붙어 보였다)
        if (new File(analyzerService.dumpFilesDir(), safe).exists()) {
            logger.warn("[CoreDump] action=upload result=DUPLICATE_NAME filename={} by={}", safe, who);
            return duplicateCore(safe);
        }

        File coreTemp = null;
        File execTemp = null;
        try {
            // tmp/ 에 받은 뒤 같은 이름이 없을 때만 옮긴다 — 동시에 같은 이름을 올려도 먼저 옮긴 쪽만 남는다
            coreTemp = analyzerService.newUploadTemp("core");
            coreFile.transferTo(coreTemp);
            CoreDumpAnalyzerService.ExecPlacement plan = null;
            if (hasExec) {
                execTemp = analyzerService.newUploadTemp("exec");
                execFile.transferTo(execTemp);
                plan = analyzerService.planExecPlacement(safe, safeExec, execTemp);
            }
            analyzerService.moveIntoDumpFiles(coreTemp, safe);
            coreTemp = null;
            File dest = new File(analyzerService.dumpFilesDir(), safe);
            logger.info("[CoreDump] 코어 파일 업로드: {} ({} bytes) by {}", safe, dest.length(), who);

            // 실행 파일 저장 (선택) — 원본 파일명 유지 + 페어링 등록
            String executableName = null;
            if (hasExec) {
                analyzerService.applyExecPlacement(plan, execTemp, safeExec);
                execTemp = null;
                analyzerService.saveExecPairing(safe, safeExec);
                executableName = safeExec;
                logger.info("[CoreDump] 실행 파일 업로드: {} ({} bytes, {}) by {}", executableName,
                        new File(analyzerService.dumpFilesDir(), safeExec).length(), plan, who);
            }

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("status", "ok");
            response.put("filename", safe);
            response.put("executableName", executableName);
            return ResponseEntity.ok(response);

        } catch (IllegalStateException e) {
            // 같은 이름 경합 또는 실행 파일 이름 충돌 — 아무것도 덮어쓰지 않았다
            logger.warn("[CoreDump] action=upload result=CONFLICT filename={} exec={} reason='{}' by={}",
                    safe, safeExec, e.getMessage(), who);
            File coreDest = new File(analyzerService.dumpFilesDir(), safe);
            if (coreTemp != null && coreDest.exists()) return duplicateName(e.getMessage(), "core", safe);
            // 코어를 넣은 뒤 실행 파일만 졌다 — 이 요청이 넣은 코어를 거둬야 이름을 바꾼 재전송이 자기 코어와 겹치지 않는다
            if (coreTemp == null) deleteTemp(coreDest);
            return duplicateName(e.getMessage(), "exec", safeExec);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("status", "error", "message", e.getMessage()));
        } catch (java.io.IOException e) {
            logger.error("[CoreDump] 업로드 I/O 실패: filename='{}', by={}, reason={}",
                    safe, who, e.getMessage(), e);
            return ResponseEntity.internalServerError().body(Map.of("status", "error",
                    "message", PublicErrors.text(logger, "파일 저장 중 오류가 발생했습니다", e)));
        } catch (Exception e) {
            logger.error("[CoreDump] 업로드 실패: filename='{}', by={}", safe, who, e);
            return ResponseEntity.internalServerError().body(Map.of("status", "error",
                    "message", PublicErrors.text(logger, "업로드 중 오류가 발생했습니다", e)));
        } finally {
            deleteTemp(coreTemp);
            deleteTemp(execTemp);
        }
    }

    private ResponseEntity<Map<String, Object>> duplicateCore(String safe) {
        return duplicateName("같은 이름의 코어 덤프 파일이 이미 있습니다: " + safe
                + " — 파일 이름을 바꾸거나 기존 파일을 지운 뒤 올려 주세요.", "core", safe);
    }

    /** 409 — 어느 파일({@code field}: core·exec)의 이름이 겹쳤고 무엇으로 바꾸면 되는지 함께 준다. */
    private ResponseEntity<Map<String, Object>> duplicateName(String message, String field, String name) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("status", "error", "code", "DUPLICATE_NAME",
                "message", message, "field", field, "suggestedName",
                UniqueNames.timestamped(name, LocalDateTime.now(), UniqueNames.inDir(analyzerService.dumpFilesDir()))));
    }

    private static void deleteTemp(File f) {
        if (f == null) return;
        try {
            java.nio.file.Files.deleteIfExists(f.toPath());
        } catch (java.io.IOException e) {
            logger.warn("[CoreDump] 업로드 임시 파일 삭제 실패: {} — {}", f.getAbsolutePath(), e.getMessage());
        }
    }

    // ── 다운로드 ──────────────────────────────────────────────────

    @GetMapping("/api/core-dump/download/{filename:.+}")
    public ResponseEntity<Resource> download(@PathVariable String filename, Principal principal) {
        String safe = analyzerService.validateCoreDumpFilename(filename);
        String who = principal != null ? principal.getName() : "unknown";
        File file = new File(analyzerService.dumpFilesDir(), safe);
        if (!file.exists() || !file.isFile()) {
            logger.warn("[CoreDump] action=download FAILED filename={} reason=NOT_FOUND by={}", safe, who);
            return ResponseEntity.notFound().build();
        }
        logger.info("[CoreDump] action=download filename={} size={} by={}", safe, FormatUtils.formatBytes(file.length()), who);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, HttpHeaderValues.attachment(safe))   // 함정 71
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .contentLength(file.length())
                .body(new FileSystemResource(file));
    }

    // ── PDF 크래시 리포트 ─────────────────────────────────────────
    // 힙덤프 HeapReportApiController.downloadPrintPdf 와 1:1 대칭.
    // mode=download(기본) → attachment, mode=inline → 리포트 탭 iframe 미리보기용.
    // rev 가 있으면 보존된 과거 리비전으로 리포트 생성 (blank = 현재 결과).

    @GetMapping("/core-dump/analyze/{filename:.+}/print-pdf")
    public ResponseEntity<byte[]> printPdf(
            @PathVariable String filename,
            @RequestParam(name = "mode", defaultValue = "download") String mode,
            @RequestParam(name = "rev", required = false) String rev,
            Principal principal) {
        // 힙 PrintPdf 와 같은 규칙 — download 성공은 INFO, inline 미리보기 성공은 DEBUG, 실패는 항상 남긴다
        boolean inline = "inline".equalsIgnoreCase(mode);
        String action = inline ? "pdf-preview" : "pdf-download";
        String who = principal != null ? principal.getName() : "unknown";
        long t0 = System.currentTimeMillis();
        try {
            String safe = analyzerService.validateCoreDumpFilename(filename);
            boolean viewingRevision = rev != null && !rev.isBlank();
            Optional<CoreDumpAnalysisResult> resultOpt = viewingRevision
                    ? analyzerService.loadRevisionResult(safe, rev)
                    : analyzerService.loadResult(safe);
            CoreDumpAnalysisResult result = resultOpt.orElse(null);
            // 성공 판정은 결과 화면 탭 렌더 가드와 동일 — GDB 파일 인식 실패(시그널 없음 + 오류만)면 404
            if (result == null || !isReportable(result)) {
                logger.warn("[CoreDump-PDF] action={} result=FAIL file={} rev={} reason={} by={}",
                        action, safe, viewingRevision ? rev : "-",
                        result == null ? "NO_RESULT" : "NOT_REPORTABLE", who);
                return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
            }

            String revLabel = viewingRevision ? rev : null;
            byte[] pdf = pdfReportService.renderCorePdf(safe, revLabel, result);
            long elapsed = System.currentTimeMillis() - t0;
            if (inline) {
                logger.debug("[CoreDump-PDF] action={} result=OK file={} rev={} size={} elapsed={}ms by={}",
                        action, safe, viewingRevision ? rev : "-", FormatUtils.formatBytes(pdf.length), elapsed, who);
            } else {
                logger.info("[CoreDump-PDF] action={} result=OK file={} rev={} size={} elapsed={}ms by={}",
                        action, safe, viewingRevision ? rev : "-", FormatUtils.formatBytes(pdf.length), elapsed, who);
            }

            // 코어는 확장자가 임의(.core / core.12345 / 임의명)라 힙식 확장자 제거 정규식 부적합 — .core 접미사만 제거
            String base = safe.replaceAll("\\.core$", "");
            if (viewingRevision) base += "-" + rev;
            base += "-crash-report.pdf";
            String disposition = "inline".equalsIgnoreCase(mode) ? "inline" : "attachment";

            HttpHeaders h = new HttpHeaders();
            h.setContentType(MediaType.APPLICATION_PDF);
            h.add(HttpHeaders.CONTENT_DISPOSITION, HttpHeaderValues.contentDisposition(disposition, base));
            h.setCacheControl("no-store");
            h.add("X-Content-Type-Options", "nosniff");
            return new ResponseEntity<>(pdf, h, HttpStatus.OK);
        } catch (IllegalArgumentException e) {
            logger.warn("[CoreDump-PDF] action={} result=FAIL file={} reason=INVALID_FILENAME by={} — {}",
                    action, filename, who, e.getMessage());
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).build();
        } catch (Exception e) {
            logger.error("[CoreDump-PDF] action={} result=FAIL file={} reason=RENDER_ERROR elapsed={}ms by={} — {}",
                    action, filename, System.currentTimeMillis() - t0, who, e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }
    }

    /** 리포트 생성 가능 판정 — 결과 화면 탭 가드 {@code crashSignal != null or errorMessage == null} 와 동일. */
    static boolean isReportable(CoreDumpAnalysisResult result) {
        return result.getCrashSignal() != null
                || result.getErrorMessage() == null || result.getErrorMessage().isEmpty();
    }

    // ── SSE 분석 진행 스트림 ──────────────────────────────────────

    @GetMapping(value = "/core-dump/analyze-progress/{filename:.+}",
                produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamProgress(@PathVariable String filename, Principal principal) {
        String safe = analyzerService.validateCoreDumpFilename(filename);
        String who = principal != null ? principal.getName() : "unknown";
        long timeoutMs = config.getCoreDumpTimeoutMinutes() * 60L * 1000;
        SseEmitter emitter = new SseEmitter(timeoutMs);

        logger.info("[CoreDump] action=analyze-request filename={} by={}", safe, who);
        Future<?> task = analyzerService.analyzeWithProgress(safe, emitter, who);
        Runnable cancel = () -> {
            if (task != null && !task.isDone()) task.cancel(true);
        };
        emitter.onTimeout(cancel);
        emitter.onError(e -> cancel.run());
        emitter.onCompletion(cancel);
        return emitter;
    }

    // ── 이력 조회 ─────────────────────────────────────────────────

    @GetMapping("/api/core-dump/history")
    public ResponseEntity<List<CoreDumpAnalysisEntity>> getHistory() {
        return ResponseEntity.ok(analyzerService.getHistory());
    }

    // ── 삭제 ──────────────────────────────────────────────────────

    @DeleteMapping("/api/core-dump/{filename:.+}")
    public ResponseEntity<Map<String, Object>> deleteDump(@PathVariable String filename,
                                                          @RequestParam(defaultValue = "true") boolean deleteFile,
                                                          Principal principal) {
        String who = principal != null ? principal.getName() : "unknown";
        String safe;
        try {
            safe = analyzerService.validateCoreDumpFilename(filename);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("status", "error",
                    "message", e.getMessage()));
        }
        try {
            if (deleteFile) {
                analyzerService.deleteDump(safe);
                logger.info("[CoreDump] action=delete, filename={}, deleteFile=true, by={}", safe, who);
            } else {
                analyzerService.deleteHistoryOnly(safe);
                logger.info("[CoreDump] action=delete-history-only, filename={}, deleteFile=false, by={}", safe, who);
            }
            return ResponseEntity.ok(Map.of("status", "ok", "filename", safe));
        } catch (Exception e) {
            logger.error("[CoreDump] 삭제 실패: filename={}, deleteFile={}, by={}, reason={}",
                    safe, deleteFile, who, e.getMessage(), e);
            return ResponseEntity.internalServerError().body(Map.of("status", "error",
                    "message", PublicErrors.text(logger, "삭제 중 오류가 발생했습니다", e)));
        }
    }

    // ── 소스 코드 뷰어 ──────────────────────────────────────────────

    @GetMapping("/api/core-dump/{filename:.+}/source")
    public ResponseEntity<Map<String, Object>> getSourceCode(
            @PathVariable String filename,
            @RequestParam String location,
            @RequestParam(defaultValue = "8") int context,
            Principal principal) {
        String safe;
        try {
            safe = analyzerService.validateCoreDumpFilename(filename);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
        if (!analyzerService.existsAnalysis(safe)) {
            return ResponseEntity.notFound().build();
        }
        // 경로·확장자·디렉토리·크기·context 상한 검사는 서비스가 한다(보안 조사 S1-007)
        String who = principal != null ? principal.getName() : "unknown";
        Map<String, Object> result = analyzerService.readSourceContext(safe, location, context, who);
        return ResponseEntity.ok(result);
    }

    // ── 재분석 ───────────────────────────────────────────────────

    @PostMapping("/api/core-dump/reanalyze/{filename:.+}")
    public ResponseEntity<Map<String, Object>> reanalyze(@PathVariable String filename,
                                                         Principal principal) {
        String who = principal != null ? principal.getName() : "unknown";
        String safe;
        try {
            safe = analyzerService.validateCoreDumpFilename(filename);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("status", "error",
                    "message", e.getMessage()));
        }

        if (analyzerService.isAnalyzing(safe)) {
            return ResponseEntity.badRequest().body(Map.of("status", "error",
                    "message", "이미 분석이 진행 중입니다."));
        }

        // 기존 result.json 은 삭제하지 않고 revisions/{ts}/ 로 이관해 보존한다.
        // 이관이므로 현재 result.json 이 사라져 새 SSE 연결이 재분석을 트리거한다.
        String revisionId;
        try {
            revisionId = analyzerService.archiveCurrentResult(safe);
        } catch (java.io.IOException e) {
            logger.error("[CoreDump] 기존 결과 보존 실패 — 재분석 중단: filename={}, by={}, reason={}",
                    safe, who, e.getMessage(), e);
            return ResponseEntity.internalServerError().body(Map.of("status", "error",
                    "message", PublicErrors.text(logger, "기존 분석 결과를 보존하지 못해 재분석을 중단했습니다", e)));
        }

        logger.info("[CoreDump] action=reanalyze, filename={}, archivedRevision={}, by={}",
                safe, revisionId != null ? revisionId : "none", who);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "ok");
        body.put("filename", safe);
        body.put("archivedRevision", revisionId);
        body.put("message", "/core-dump/progress/" + safe + " 로 이동하여 재분석을 시작하세요.");
        return ResponseEntity.ok(body);
    }

    // ── 분석 리비전 목록 ──────────────────────────────────────────

    @GetMapping("/api/core-dump/{filename:.+}/revisions")
    public ResponseEntity<List<com.heapdump.analyzer.model.dto.CoreDumpRevision>> listRevisions(
            @PathVariable String filename) {
        String safe = analyzerService.validateCoreDumpFilename(filename);
        return ResponseEntity.ok(analyzerService.listRevisions(safe));
    }

    // ── exec 첨부 (기존 코어에 실행 파일 연결) ─────────────────────
    // 업로드 파일(multipart) 또는 서버에 이미 있는 파일명(execFilename) 둘 다 허용.

    @PostMapping("/api/core-dump/{filename:.+}/exec")
    public ResponseEntity<Map<String, Object>> attachExec(
            @PathVariable String filename,
            @RequestParam(value = "execFile", required = false) MultipartFile execFile,
            @RequestParam(value = "execFilename", required = false) String execFilename,
            Principal principal) {

        String who = principal != null ? principal.getName() : "unknown";
        String safe;
        try {
            safe = analyzerService.validateCoreDumpFilename(filename);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("status", "error", "message", e.getMessage()));
        }

        boolean hasUpload = execFile != null && !execFile.isEmpty();
        boolean hasExisting = execFilename != null && !execFilename.isBlank();
        if (!hasUpload && !hasExisting) {
            return ResponseEntity.badRequest().body(Map.of("status", "error",
                    "message", "실행 파일(execFile) 또는 서버 파일명(execFilename)이 필요합니다."));
        }

        File coreFile = new File(analyzerService.dumpFilesDir(), safe);
        if (!coreFile.isFile()) {
            return ResponseEntity.badRequest().body(Map.of("status", "error",
                    "message", "코어 파일을 찾을 수 없습니다: " + safe));
        }

        File execTemp = null;
        String safeExec = null;
        try {
            if (hasUpload) {
                String origExec = execFile.getOriginalFilename();
                safeExec = (origExec != null && !origExec.isBlank())
                        ? analyzerService.validateCoreDumpFilename(origExec)
                        : safe + ".exec";
                // S3-009: 받은 파일은 tmp/ 에 두고, 덮어써도 되는 경우(이 코어에만 연결된 실행 파일)에만 바꾼다
                execTemp = analyzerService.newUploadTemp("exec");
                execFile.transferTo(execTemp);
                CoreDumpAnalyzerService.ExecPlacement plan = analyzerService.planExecPlacement(safe, safeExec, execTemp);
                analyzerService.applyExecPlacement(plan, execTemp, safeExec);
                execTemp = null;
                logger.info("[CoreDump] 실행 파일 업로드(첨부): {} ({} bytes, {}) by {}",
                        safeExec, new File(analyzerService.dumpFilesDir(), safeExec).length(), plan, who);
            } else {
                safeExec = analyzerService.validateCoreDumpFilename(execFilename);
                if (!new File(analyzerService.dumpFilesDir(), safeExec).isFile()) {
                    return ResponseEntity.badRequest().body(Map.of("status", "error",
                            "message", "서버에 실행 파일이 없습니다: " + safeExec));
                }
                // S3-009: 다른 코어 덤프를 실행 파일로 연결하면 그 코어가 목록에서 숨겨지고 이 코어와 함께 지워진다
                analyzerService.checkExecTarget(safe, safeExec);
            }
            analyzerService.saveExecPairing(safe, safeExec);
            logger.info("[CoreDump] action=attach-exec, filename={}, exec={}, by={}", safe, safeExec, who);
            return ResponseEntity.ok(Map.of("status", "ok", "filename", safe, "executableName", safeExec));

        } catch (IllegalStateException e) {
            logger.warn("[CoreDump] action=attach-exec result=CONFLICT filename={} exec={} reason='{}' by={}",
                    safe, safeExec, e.getMessage(), who);
            // 서버에 있는 파일을 고른 경우(execFilename)는 이름을 바꿔 올릴 대상이 아니다
            if (hasUpload) return duplicateName(e.getMessage(), "exec", safeExec);
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("status", "error",
                    "code", "DUPLICATE_NAME", "message", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("status", "error", "message", e.getMessage()));
        } catch (Exception e) {
            logger.error("[CoreDump] exec 첨부 실패: filename={}, by={}", safe, who, e);
            return ResponseEntity.internalServerError().body(Map.of("status", "error",
                    "message", PublicErrors.text(logger, "실행 파일 연결 중 오류가 발생했습니다", e)));
        } finally {
            deleteTemp(execTemp);
        }
    }

    // ── exec 페어링 해제 ──────────────────────────────────────────

    @DeleteMapping("/api/core-dump/{filename:.+}/exec")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> unpairExec(
            @PathVariable String filename, Principal principal) {
        String safe;
        try {
            safe = analyzerService.validateCoreDumpFilename(filename);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("status", "error", "message", e.getMessage()));
        }
        String who = principal != null ? principal.getName() : "unknown";
        try {
            analyzerService.unpairExec(safe);
            logger.info("[CoreDump] action=unpair-exec, filename={}, by={}", safe, who);
            return ResponseEntity.ok(Map.of("status", "ok", "filename", safe));
        } catch (java.io.IOException e) {
            logger.error("[CoreDump] exec 페어링 해제 실패: filename={}, by={}, reason={}", safe, who, e.getMessage());
            return ResponseEntity.internalServerError().body(
                    Map.of("status", "error", "message", PublicErrors.text(logger, "페어링 해제 실패", e)));
        }
    }

    // ── sysroot 라이브러리 번들 (별도 서버 분석 심볼 정확도 복원) ──
    // 원격 출처 코어는 출처 서버에서 tar 스트리밍 자동 수집, 그 외는 tar.gz 수동 업로드.
    // 번들 존재 시 재분석이 -iex "set sysroot" 로 원본 서버 라이브러리를 사용한다.

    @GetMapping("/api/core-dump/{filename:.+}/libs")
    public ResponseEntity<Map<String, Object>> getLibBundleStatus(@PathVariable String filename) {
        String safe;
        try {
            safe = analyzerService.validateCoreDumpFilename(filename);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("status", "error", "message", e.getMessage()));
        }
        CoreDumpSysrootService.SysrootStatus st = sysrootService.status(safe);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "ok");
        body.put("present", st.present());
        body.put("fileCount", st.fileCount());
        body.put("totalBytes", st.totalBytes());
        body.put("collectable", st.collectable());
        body.put("originServerName", st.originServerName());
        return ResponseEntity.ok(body);
    }

    @PostMapping("/api/core-dump/{filename:.+}/collect-libs")
    public ResponseEntity<Map<String, Object>> collectLibBundle(@PathVariable String filename,
                                                                Principal principal) {
        String who = principal != null ? principal.getName() : "unknown";
        String safe;
        try {
            safe = analyzerService.validateCoreDumpFilename(filename);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("status", "error", "message", e.getMessage()));
        }

        Optional<CoreDumpAnalysisResult> resultOpt = analyzerService.loadResult(safe);
        if (resultOpt.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("status", "error", "code", "NO_RESULT",
                    "message", "분석 결과가 없습니다 — 라이브러리 목록은 1차 분석 결과에서 얻으므로 먼저 분석을 수행하세요."));
        }
        Optional<TargetServer> originOpt = sysrootService.findOriginServer(safe);
        if (originOpt.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("status", "error", "code", "NO_ORIGIN",
                    "message", "이 코어의 출처 서버를 전송 이력에서 찾을 수 없습니다 — 수동 업로드(tar.gz)를 사용하세요."));
        }

        try {
            CoreDumpSysrootService.CollectResult r =
                    sysrootService.collectFromOrigin(originOpt.get(), safe, resultOpt.get());
            logger.info("[CoreDump] action=collect-libs server={} filename={} collected={}/{} bytes={} by={}",
                    r.serverName(), safe, r.collected(), r.requested(), r.totalBytes(), who);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", "ok");
            body.put("serverName", r.serverName());
            body.put("requested", r.requested());
            body.put("collected", r.collected());
            body.put("missing", r.missing());
            body.put("totalBytes", r.totalBytes());
            return ResponseEntity.ok(body);
        } catch (IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("status", "error", "code", "NO_RESULT",
                    "message", e.getMessage()));
        } catch (Exception e) {
            logger.error("[CoreDump] action=collect-libs 실패: filename={}, by={}, reason={}",
                    safe, who, e.getMessage(), e);
            return ResponseEntity.internalServerError().body(Map.of("status", "error", "code", "SSH_FAIL",
                    "message", PublicErrors.text(logger, "라이브러리 수집 실패", e)));
        }
    }

    /**
     * 라이브러리 번들 업로드 — **형식 제약 없음**. 아카이브(tar/tar.gz/tgz/tar.bz2/tar.xz/zip)는
     * 해제하고, 그 외 파일은 개별 라이브러리(.so 등)로 번들에 담는다(매직 바이트로 판정 — 확장자 무관).
     * 여러 파일을 한 번에 올릴 수 있고, 기존 번들에 **병합**된다.
     */
    @PostMapping("/api/core-dump/{filename:.+}/libs")
    public ResponseEntity<Map<String, Object>> uploadLibBundle(
            @PathVariable String filename,
            @RequestParam("bundleFile") MultipartFile[] bundleFile,
            Principal principal) {
        String who = principal != null ? principal.getName() : "unknown";
        String safe;
        try {
            safe = analyzerService.validateCoreDumpFilename(filename);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("status", "error", "message", e.getMessage()));
        }
        // S3-009: 없는 코어 이름으로 번들을 먼저 쌓아 두면 나중에 그 이름으로 올라오는 남의 코어의 set sysroot 에 쓰였다
        if (!new File(analyzerService.dumpFilesDir(), safe).isFile()) {
            logger.warn("[CoreDump] action=upload-libs result=NO_CORE filename={} by={}", safe, who);
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("status", "error",
                    "message", "코어 덤프 파일을 찾을 수 없습니다: " + safe));
        }
        List<MultipartFile> uploads = bundleFile == null ? List.of()
                : Arrays.stream(bundleFile).filter(f -> f != null && !f.isEmpty()).toList();
        if (uploads.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("status", "error",
                    "message", "업로드할 파일(bundleFile)이 필요합니다."));
        }

        List<File> temps = new ArrayList<>();
        try {
            analyzerService.tmpDir().mkdirs();
            List<CoreDumpSysrootService.UploadItem> items = new ArrayList<>();
            for (MultipartFile mf : uploads) {
                File temp = new File(analyzerService.tmpDir(),
                        "libs_upload_" + UUID.randomUUID().toString().substring(0, 8) + ".bin");
                temps.add(temp);
                mf.transferTo(temp);
                items.add(new CoreDumpSysrootService.UploadItem(temp, mf.getOriginalFilename()));
            }
            CoreDumpSysrootService.UploadResult r = sysrootService.ingestUploads(items, safe);
            logger.info("[CoreDump] action=upload-libs filename={} files={} archives={} singles={} "
                            + "extracted={} skippedLinks={} bytes={} by={}",
                    safe, uploads.size(), r.archives(), r.singles(),
                    r.extracted(), r.skippedLinks(), r.totalBytes(), who);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", "ok");
            body.put("extracted", r.extracted());
            body.put("skippedLinks", r.skippedLinks());
            body.put("totalBytes", r.totalBytes());
            body.put("archives", r.archives());
            body.put("singles", r.singles());
            return ResponseEntity.ok(body);
        } catch (java.io.IOException e) {
            logger.warn("[CoreDump] action=upload-libs 실패: filename={}, by={}, reason={}",
                    safe, who, e.getMessage());
            return ResponseEntity.badRequest().body(Map.of("status", "error",
                    "message", PublicErrors.text(logger, "번들 처리 실패", e)));
        } catch (Exception e) {
            logger.error("[CoreDump] action=upload-libs 오류: filename={}, by={}", safe, who, e);
            return ResponseEntity.internalServerError().body(Map.of("status", "error",
                    "message", PublicErrors.text(logger, "번들 업로드 중 오류가 발생했습니다", e)));
        } finally {
            for (File t : temps) {
                if (t.exists() && !t.delete())
                    logger.warn("[CoreDump] 번들 업로드 임시 파일 삭제 실패: {}", t.getAbsolutePath());
            }
        }
    }

    @DeleteMapping("/api/core-dump/{filename:.+}/libs")
    public ResponseEntity<Map<String, Object>> deleteLibBundle(@PathVariable String filename,
                                                               Principal principal) {
        String who = principal != null ? principal.getName() : "unknown";
        String safe;
        try {
            safe = analyzerService.validateCoreDumpFilename(filename);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("status", "error", "message", e.getMessage()));
        }
        sysrootService.deleteBundle(safe);
        logger.info("[CoreDump] action=delete-libs filename={} by={}", safe, who);
        return ResponseEntity.ok(Map.of("status", "ok", "filename", safe));
    }

    // ── AI 크래시 분석 ────────────────────────────────────────────
    // heap 의 /api/llm/analyze 흐름을 미러링. ai_insights 테이블을
    // 합성 키("__core__:" + filename)로 재사용한다(별도 테이블 없음).

    @PostMapping("/api/core-dump/{filename:.+}/ai-analyze")
    public ResponseEntity<Map<String, Object>> aiAnalyze(@PathVariable String filename,
                                                         Principal principal) {
        String who = principal != null ? principal.getName() : "unknown";
        String safe;
        try {
            safe = analyzerService.validateCoreDumpFilename(filename);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false,
                    "errorCode", "INVALID_FILENAME", "error", e.getMessage()));
        }

        if (!analyzerService.isLlmEnabled()) {
            logger.info("[CoreDump-AI] action=analyze 거부 — LLM 비활성, filename={}, by={}", safe, who);
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("success", false);
            err.put("errorCode", "LLM_DISABLED");
            err.put("error", "AI 분석이 비활성화되어 있습니다. 설정에서 LLM 을 활성화하세요.");
            return ResponseEntity.ok(err);
        }

        long reqStart = System.currentTimeMillis();
        Map<String, Object> result = analyzerService.analyzeCrashWithAi(safe);
        long elapsed = System.currentTimeMillis() - reqStart;

        boolean success = Boolean.TRUE.equals(result.get("success"));
        Object dataObj = result.get("data");
        String severity = null;
        if (dataObj instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> dm = (Map<String, Object>) dataObj;
            severity = (String) dm.get("severity");
        }

        if (success) {
            logger.info("[CoreDump-AI] action=analyze filename={} severity={} elapsed={}ms model={} by={}",
                    safe, severity, elapsed, result.get("model"), who);
            String key = CoreDumpAnalyzerService.coreInsightKey(safe);
            Map<String, Object> toStore = new LinkedHashMap<>();
            toStore.put("model", result.get("model"));
            toStore.put("latencyMs", result.get("latencyMs"));
            if (dataObj instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> dataMap = (Map<String, Object>) dataObj;
                toStore.putAll(dataMap);
            }
            try {
                analyzerService.saveAiInsight(key, toStore);
                result.put("saved", true);
                result.put("savedTo", "database");
                if (toStore.get("analysedAt") != null) result.put("analysedAt", toStore.get("analysedAt"));
            } catch (Exception saveEx) {
                logger.error("[CoreDump-AI] action=analyze 저장 실패 — filename={}, msg={}", safe, saveEx.getMessage());
                result.put("saved", false);
                result.put("saveError", PublicErrors.only(logger, "저장하지 못했습니다", saveEx));
                result.put("saveErrorCode", "SAVE_FAILED");
                result.put("retryPayload", toStore);
            }
        } else {
            logger.warn("[CoreDump-AI] action=analyze 실패 — filename={}, errorCode={}, elapsed={}ms, by={}",
                    safe, result.get("errorCode"), elapsed, who);
        }
        return com.heapdump.analyzer.service.LlmRateLimitService.toResponse(result);
    }

    @GetMapping("/api/core-dump/{filename:.+}/ai-insight")
    public ResponseEntity<Map<String, Object>> getAiInsight(@PathVariable String filename) {
        String safe;
        try {
            safe = analyzerService.validateCoreDumpFilename(filename);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("found", false, "error", e.getMessage()));
        }
        Map<String, Object> insight = analyzerService.loadAiInsight(CoreDumpAnalyzerService.coreInsightKey(safe));
        if (insight == null) {
            return ResponseEntity.ok(Map.of("found", false));
        }
        insight.put("found", true);
        insight.put("savedTo", "database");
        return ResponseEntity.ok(insight);
    }

    @DeleteMapping("/api/core-dump/{filename:.+}/ai-insight")
    public ResponseEntity<Map<String, Object>> deleteAiInsight(@PathVariable String filename,
                                                               Principal principal) {
        String who = principal != null ? principal.getName() : "unknown";
        String safe;
        try {
            safe = analyzerService.validateCoreDumpFilename(filename);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "error", e.getMessage()));
        }
        boolean deleted = analyzerService.deleteAiInsight(CoreDumpAnalyzerService.coreInsightKey(safe));
        logger.info("[CoreDump-AI] action=delete-insight filename={} deleted={} by={}", safe, deleted, who);
        return ResponseEntity.ok(Map.of("success", deleted));
    }
}
