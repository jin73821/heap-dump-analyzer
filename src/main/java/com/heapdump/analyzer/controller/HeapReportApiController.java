package com.heapdump.analyzer.controller;

import com.heapdump.analyzer.util.PublicErrors;
import com.heapdump.analyzer.model.ComponentDetailParsed;
import com.heapdump.analyzer.model.HeapAnalysisResult;
import com.heapdump.analyzer.service.HeapDumpAnalyzerService;
import com.heapdump.analyzer.service.PdfReportService;
import com.heapdump.analyzer.util.AuthUtil;
import com.heapdump.analyzer.util.FilenameValidator;
import com.heapdump.analyzer.util.FormatUtils;
import com.heapdump.analyzer.util.HttpHeaderValues;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * MAT 리포트 HTML/iframe + PDF + 로그 + thread stacks API (Phase 4B-2).
 */
@Controller
public class HeapReportApiController {

    private static final Logger logger = LoggerFactory.getLogger(HeapReportApiController.class);

    private static final Set<String> ALLOWED_REPORT_TYPES = Set.of("overview", "top_components", "suspects", "dominator_tree");

    // Dominator Refs SSE: LRU 캐시(최대 200 항목) + 파일별 동시 MAT 쿼리 제한(최대 2)
    private static final Map<String, Map<String, Object>> DOM_REF_CACHE =
            Collections.synchronizedMap(new LinkedHashMap<String, Map<String, Object>>(201, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Map<String, Object>> eldest) {
                    return size() > 200;
                }
            });
    private static final ConcurrentHashMap<String, Semaphore> DOM_SEMAPHORES = new ConcurrentHashMap<>();

    // Dominator Refs lazy 폴백: incoming/outgoing 병렬 실행 전용 데몬 풀
    private static final ExecutorService LAZY_POOL =
            Executors.newFixedThreadPool(6, r -> {
                Thread th = new Thread(r, "mat-lazy-parallel");
                th.setDaemon(true);
                return th;
            });

    private final HeapDumpAnalyzerService analyzerService;
    private final PdfReportService pdfReportService;

    public HeapReportApiController(HeapDumpAnalyzerService analyzerService,
                                   PdfReportService pdfReportService) {
        this.analyzerService = analyzerService;
        this.pdfReportService = pdfReportService;
    }

    /**
     * PDF 바이트 스트림. mode=download(기본) → attachment, mode=inline → iframe 미리보기용.
     */
    @GetMapping("/analyze/{filename:.+}/print-pdf")
    public ResponseEntity<byte[]> downloadPrintPdf(
            @PathVariable String filename,
            @RequestParam(name = "mode", defaultValue = "download") String mode,
            java.security.Principal principal) {
        // 저장(download)은 사용자 행위라 성공도 INFO, 리포트 탭 iframe 미리보기(inline)는 탭을 열 때마다 와서 성공만 DEBUG.
        // 실패는 모드와 무관하게 남긴다 — 사용자는 빈 탭/깨진 다운로드만 보고 이유를 모른다.
        boolean inline = "inline".equalsIgnoreCase(mode);
        String action = inline ? "pdf-preview" : "pdf-download";
        String who = principal != null ? principal.getName() : "unknown";
        long t0 = System.currentTimeMillis();
        try {
            String safe = FilenameValidator.validate(filename);
            HeapAnalysisResult result = analyzerService.getCachedResult(safe);
            if (result == null
                    || result.getAnalysisStatus() != HeapAnalysisResult.AnalysisStatus.SUCCESS) {
                logger.warn("[PrintPdf] action={} result=FAIL file={} reason=NO_SUCCESS_RESULT status={} by={}",
                        action, safe, result == null ? "none" : result.getAnalysisStatus(), who);
                return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
            }

            byte[] pdf = pdfReportService.renderPrintPdf(safe, result);
            long elapsed = System.currentTimeMillis() - t0;
            if (inline) {
                logger.debug("[PrintPdf] action={} result=OK file={} size={} elapsed={}ms by={}",
                        action, safe, FormatUtils.formatBytes(pdf.length), elapsed, who);
            } else {
                logger.info("[PrintPdf] action={} result=OK file={} size={} elapsed={}ms by={}",
                        action, safe, FormatUtils.formatBytes(pdf.length), elapsed, who);
            }

            String base = safe.replaceAll("\\.(hprof|bin|dump)(\\.gz)?$", "") + "-report.pdf";
            String disposition = "inline".equalsIgnoreCase(mode) ? "inline" : "attachment";

            HttpHeaders h = new HttpHeaders();
            h.setContentType(MediaType.APPLICATION_PDF);
            h.add(HttpHeaders.CONTENT_DISPOSITION, HttpHeaderValues.contentDisposition(disposition, base));
            h.setCacheControl("no-store");
            h.add("X-Content-Type-Options", "nosniff");
            return new ResponseEntity<>(pdf, h, HttpStatus.OK);
        } catch (IllegalArgumentException e) {
            logger.warn("[PrintPdf] action={} result=FAIL file={} reason=INVALID_FILENAME by={} — {}",
                    action, filename, who, e.getMessage());
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).build();
        } catch (Exception e) {
            logger.error("[PrintPdf] action={} result=FAIL file={} reason=RENDER_ERROR elapsed={}ms by={} — {}",
                    action, filename, System.currentTimeMillis() - t0, who, e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }
    }

    @GetMapping(value = "/analyze/log/{filename:.+}", produces = MediaType.TEXT_PLAIN_VALUE)
    @ResponseBody
    public ResponseEntity<String> getMatLog(
            @PathVariable String filename,
            @RequestParam(defaultValue = "0")     int offset,
            @RequestParam(defaultValue = "10000") int limit) {
        filename = FilenameValidator.validate(filename);
        HeapAnalysisResult result = analyzerService.getCachedResult(filename);
        if (result == null || result.getMatLog() == null)
            return ResponseEntity.notFound().build();
        String log   = result.getMatLog();
        int    start = Math.min(offset, log.length());
        int    end   = Math.min(start + limit, log.length());
        return ResponseEntity.ok()
                .header("X-Log-Total-Length", String.valueOf(log.length()))
                .header("X-Log-Offset",       String.valueOf(start))
                .header("X-Log-Has-More",     String.valueOf(end < log.length()))
                .body(log.substring(start, end));
    }

    @GetMapping("/report/{filename:.+}/overview")
    @ResponseBody
    public ResponseEntity<String> overviewHtml(@PathVariable String filename) {
        filename = FilenameValidator.validate(filename);
        HeapAnalysisResult r = analyzerService.getCachedResult(filename);
        return htmlResponse(r != null ? r.getOverviewHtml() : null);
    }

    @GetMapping("/report/{filename:.+}/suspects")
    @ResponseBody
    public ResponseEntity<String> suspectsHtml(@PathVariable String filename) {
        filename = FilenameValidator.validate(filename);
        HeapAnalysisResult r = analyzerService.getCachedResult(filename);
        return htmlResponse(r != null ? r.getSuspectsHtml() : null);
    }

    @GetMapping("/report/{filename:.+}/top_components")
    @ResponseBody
    public ResponseEntity<String> topComponentsHtml(@PathVariable String filename) {
        filename = FilenameValidator.validate(filename);
        HeapAnalysisResult r = analyzerService.getCachedResult(filename);
        return htmlResponse(r != null ? r.getTopComponentsHtml() : null);
    }

    @GetMapping("/report/{filename:.+}/component-detail")
    @ResponseBody
    public ResponseEntity<String> componentDetailHtml(
            @PathVariable String filename,
            @RequestParam String className,
            @RequestParam(defaultValue = "-1") int index) {
        filename = FilenameValidator.validate(filename);
        HeapAnalysisResult r = analyzerService.getCachedResult(filename);
        if (r == null || r.getComponentDetailHtmlMap() == null) {
            logger.warn("[ComponentDetail] Not found: file={}, className={}, index={}, reason={}",
                    filename, className, index,
                    r == null ? "no saved result" : "componentDetailHtmlMap is null");
            return ResponseEntity.notFound().build();
        }

        logger.debug("[ComponentDetail] Request: file={}, className={}, index={}, mapKeys={}",
                filename, className, index, r.getComponentDetailHtmlMap().keySet());

        if (index >= 0) {
            String key = className + "#" + index;
            String html = r.getComponentDetailHtmlMap().get(key);
            if (html != null && !html.isBlank()) return htmlResponse(html);
        }

        for (Map.Entry<String, String> e : r.getComponentDetailHtmlMap().entrySet()) {
            String mapKey = e.getKey().contains("#")
                    ? e.getKey().substring(0, e.getKey().lastIndexOf('#'))
                    : e.getKey();
            if (mapKey.equals(className)) {
                return htmlResponse(e.getValue());
            }
        }

        logger.warn("[ComponentDetail] Detail not found: file={}, className={}, index={}, availableKeys={}",
                filename, className, index, r.getComponentDetailHtmlMap().keySet());
        return ResponseEntity.notFound().build();
    }

    @GetMapping("/report/{filename:.+}/component-detail-parsed")
    @ResponseBody
    public ResponseEntity<ComponentDetailParsed> componentDetailParsed(
            @PathVariable String filename,
            @RequestParam String className,
            @RequestParam(defaultValue = "-1") int index) {
        filename = FilenameValidator.validate(filename);
        HeapAnalysisResult r = analyzerService.getCachedResult(filename);
        if (r == null) return ResponseEntity.notFound().build();

        Map<String, ComponentDetailParsed> parsedMap = r.getComponentDetailParsedMap();
        if (parsedMap != null && !parsedMap.isEmpty()) {
            if (index >= 0) {
                String key = className + "#" + index;
                ComponentDetailParsed p = parsedMap.get(key);
                if (p != null) return ResponseEntity.ok(p);
            }
            for (Map.Entry<String, ComponentDetailParsed> e : parsedMap.entrySet()) {
                String mapKey = e.getKey().contains("#")
                        ? e.getKey().substring(0, e.getKey().lastIndexOf('#')) : e.getKey();
                if (mapKey.equals(className)) return ResponseEntity.ok(e.getValue());
            }
        }

        if (r.getComponentDetailHtmlMap() != null) {
            String rawHtml = null;
            if (index >= 0) {
                rawHtml = r.getComponentDetailHtmlMap().get(className + "#" + index);
            }
            if (rawHtml == null) {
                for (Map.Entry<String, String> e : r.getComponentDetailHtmlMap().entrySet()) {
                    String mapKey = e.getKey().contains("#")
                            ? e.getKey().substring(0, e.getKey().lastIndexOf('#')) : e.getKey();
                    if (mapKey.equals(className)) { rawHtml = e.getValue(); break; }
                }
            }
            if (rawHtml != null) {
                ComponentDetailParsed p =
                        analyzerService.getParser().parseComponentDetail(rawHtml, className);
                return ResponseEntity.ok(p);
            }
        }

        return ResponseEntity.notFound().build();
    }

    @GetMapping("/report/{filename:.+}/component-list")
    @ResponseBody
    public ResponseEntity<List<String>> componentList(@PathVariable String filename) {
        filename = FilenameValidator.validate(filename);
        HeapAnalysisResult r = analyzerService.getCachedResult(filename);
        if (r == null || r.getComponentDetailHtmlMap() == null)
            return ResponseEntity.ok(Collections.emptyList());
        return ResponseEntity.ok(new ArrayList<>(r.getComponentDetailHtmlMap().keySet()));
    }

    @GetMapping(value = "/report/{filename:.+}/thread-stacks", produces = MediaType.TEXT_PLAIN_VALUE)
    @ResponseBody
    public ResponseEntity<String> threadStacks(@PathVariable String filename) {
        filename = FilenameValidator.validate(filename);
        logger.info("[ThreadStacks] Thread stacks requested for: {}", filename);
        HeapAnalysisResult r = analyzerService.getCachedResult(filename);
        if (r == null || r.getThreadStacksText() == null) {
            logger.warn("[ThreadStacks] Thread stacks not found for: {}", filename);
            return ResponseEntity.notFound().build();
        }
        String text = r.getThreadStacksText();
        int lineCount = text.split("\n").length;
        logger.info("[ThreadStacks] Loaded successfully for {}: {} lines, {} bytes", filename, lineCount, text.length());
        return ResponseEntity.ok(text);
    }

    @GetMapping("/report/{filename:.+}/mat-page/{reportType}/**")
    @ResponseBody
    public ResponseEntity<byte[]> matPageFile(
            @PathVariable String filename,
            @PathVariable String reportType,
            HttpServletRequest request) {

        filename = FilenameValidator.validate(filename);

        if (!ALLOWED_REPORT_TYPES.contains(reportType)) {
            return ResponseEntity.badRequest().build();
        }

        String prefix = "/report/" + filename + "/mat-page/" + reportType + "/";
        String fullPath = request.getRequestURI();
        int idx = fullPath.indexOf(prefix);
        String entryPath = (idx >= 0) ? fullPath.substring(idx + prefix.length()) : "";

        if (entryPath.isEmpty()) {
            entryPath = "index.html";
        }

        try {
            entryPath = URLDecoder.decode(entryPath, StandardCharsets.UTF_8.name());
        } catch (Exception e) {
            return ResponseEntity.badRequest().build();
        }
        if (entryPath.contains("..") || entryPath.startsWith("/") || entryPath.contains("\\")) {
            return ResponseEntity.badRequest().build();
        }

        File zip = analyzerService.findReportZip(filename, reportType);
        if (zip == null) {
            return ResponseEntity.notFound().build();
        }

        byte[] content = readZipEntryBytes(zip, entryPath);
        if (content == null) {
            return ResponseEntity.notFound().build();
        }

        MediaType contentType = guessMediaType(entryPath);
        if (MediaType.TEXT_HTML.isCompatibleWith(contentType)) {
            String html = new String(content, StandardCharsets.UTF_8);
            html = suppressMatProtocolLinks(html);
            html = normalizeMatInlineHandlers(html);
            content = html.getBytes(StandardCharsets.UTF_8);
        }

        return ResponseEntity.ok()
                .contentType(contentType)
                .cacheControl(CacheControl.maxAge(1, TimeUnit.HOURS))
                .header("Content-Security-Policy", MAT_PAGE_CSP)   // S3-013 — 아래 MAT_PAGE_CSP 설명
                .body(content);
    }

    // ── MAT 원문 페이지 CSP (보안 조치 S3-013, 2026-12-18) ─────────────────────
    //
    // /report/{f}/mat-page/** 는 MAT ZIP 안의 HTML 을 정제 없이 같은 출처로 낸다(iframe 4개 + 스택 모달). 방어가 'MAT 가 덤프에서 온
    // 글자를 이스케이프한다' 한 겹뿐이라 MAT 결함이나 판본 변경이 그대로 저장형 XSS 가 된다(지금은 실측상 경로 없음).
    // iframe sandbox 는 쓰지 않는다 — 상위 화면이 iframe 문서에 직접 들어가 클래스명 링크를 살리고(activateClassLinksInIframe),
    // 불투명 출처가 되면 SameSite 세션 쿠키가 안 실려 MAT 의 code.js·이미지도 못 받는다.
    // 대신 스크립트를 '같은 출처 파일(code.js) + MAT 인라인 핸들러 두 종류'로만 묶는다. MAT 산출물 전수(60개 ZIP, 1,363쪽)에서
    // 인라인 스크립트는 onload="preparepage();" 와 onclick="hide(this, 'expN'); return false;" 뿐이었다. 후자는 N 이 달라 해시로
    // 묶을 수 없으므로 고정 문자열 + data-mat-exp 로 바꾼다. 'unsafe-hashes' 가 없는 오래된 브라우저에서는 MAT 의 펼치기만 멈춘다.

    /** MAT 본문 onload — 그대로 둔다. */
    static final String MAT_ONLOAD = "preparepage();";
    /** MAT 펼치기 onclick 을 바꾼 고정 문자열 — 대상 id 는 data-mat-exp 에 둔다. */
    static final String MAT_ONCLICK = "hide(this, this.dataset.matExp); return false;";
    private static final java.util.regex.Pattern MAT_HIDE_ONCLICK = java.util.regex.Pattern.compile(
            "onclick=\"hide\\(this, '([A-Za-z0-9_-]{1,64})'\\); return false;\"");

    static final String MAT_PAGE_CSP = "default-src 'self'; "
            + "script-src 'self' 'unsafe-hashes' " + cspHash(MAT_ONLOAD) + " " + cspHash(MAT_ONCLICK) + "; "
            + "style-src 'self' 'unsafe-inline'; img-src 'self' data:; object-src 'none'; base-uri 'none'; "
            + "form-action 'none'; frame-ancestors 'self'";

    static String cspHash(String inlineScript) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(inlineScript.getBytes(StandardCharsets.UTF_8));
            return "'sha256-" + java.util.Base64.getEncoder().encodeToString(d) + "'";
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 없음", e);   // 모든 JDK 에 있다
        }
    }

    /** MAT 의 {@code onclick="hide(this, 'expN'); return false;"} 를 CSP 해시 하나로 묶을 수 있는 고정 문자열로 바꾼다. */
    static String normalizeMatInlineHandlers(String html) {
        return MAT_HIDE_ONCLICK.matcher(html).replaceAll("data-mat-exp=\"$1\" onclick=\"" + MAT_ONCLICK + "\"");
    }

    // ── 내부 헬퍼 ────────────────────────────────────────────────

    private ResponseEntity<String> htmlResponse(String html) {
        if (html == null || html.isBlank()) return ResponseEntity.notFound().build();
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "html", StandardCharsets.UTF_8))
                .body(html);
    }

    private byte[] readZipEntryBytes(File zip, String entryPath) {
        try (ZipFile zf = new ZipFile(zip)) {
            ZipEntry entry = zf.getEntry(entryPath);
            if (entry == null || entry.isDirectory()) return null;
            if (entry.getSize() > 10 * 1024 * 1024) return null; // 10MB 제한

            try (InputStream is = zf.getInputStream(entry);
                 ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) != -1) baos.write(buf, 0, n);
                return baos.toByteArray();
            }
        } catch (IOException e) {
            logger.warn("[MatPage] Failed to read '{}' from ZIP {}: {}", entryPath, zip.getName(), e.getMessage());
            return null;
        }
    }

    private MediaType guessMediaType(String path) {
        String lower = path.toLowerCase();
        // charset 명시 필수 — 생략하면 프록시가 ISO-8859-1 을 채워 넣어 iframe 안 한글이 깨진다
        // (StaticResourceCharsetConfig 주석 참조). ResponseEntity.contentType() 으로 직접 지정하면
        // StringHttpMessageConverter 의 기본 charset 보정이 적용되지 않으므로 여기서 붙여야 한다.
        if (lower.endsWith(".html") || lower.endsWith(".htm")) return new MediaType("text", "html", StandardCharsets.UTF_8);
        if (lower.endsWith(".css")) return new MediaType("text", "css", StandardCharsets.UTF_8);
        if (lower.endsWith(".js")) return new MediaType("application", "javascript", StandardCharsets.UTF_8);
        if (lower.endsWith(".png")) return MediaType.IMAGE_PNG;
        if (lower.endsWith(".gif")) return MediaType.IMAGE_GIF;
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return MediaType.IMAGE_JPEG;
        if (lower.endsWith(".svg")) return new MediaType("image", "svg+xml", StandardCharsets.UTF_8);
        return MediaType.APPLICATION_OCTET_STREAM;
    }

    /**
     * MAT 데스크톱 전용 {@code mat://} 링크는 href 를 떼고 표시만 남긴다. 클래스명 링크는 상위 화면이 {@code data-mat-link} 로 찾아 살린다.
     * 보안 조치 S3-013: 종전엔 {@code href="javascript:void(0)"} 로 바꿨다 — 위 CSP 는 javascript: URL 을 막으므로 쓰지 않는다.
     */
    static String suppressMatProtocolLinks(String html) {
        return html.replaceAll(
                "href\\s*=\\s*\"mat://[^\"]*\"",
                "data-mat-link=\"1\" title=\"MAT desktop 전용 링크\" "
                        + "style=\"opacity:0.4;cursor:not-allowed\"");
    }

    /**
     * Dominator Refs 사전계산 진행 상태 — analyze 페이지가 폴링해 스피너/경과 시간을 표시한다.
     *
     * <p>재분석 직후 사전계산이 백그라운드로 수십 초~수 분 MAT 를 도는데, 그동안 화면에는
     * 아무 표시가 없었다. 행 클릭 시점의 lazy(SSE `lazy` 이벤트)와 달리 사용자 조작 없이
     * 진행되므로 별도 폴링 엔드포인트가 필요하다.
     *
     * <p>상태가 없으면(사전계산 비활성/기동 후 미실행) `{"state":"none"}`.
     */
    @GetMapping("/api/dominator-refs/status/{filename:.+}")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> dominatorRefsPrecomputeStatus(@PathVariable String filename) {
        String safe = FilenameValidator.validate(filename);
        Map<String, Object> res = new LinkedHashMap<>();
        HeapDumpAnalyzerService.DomRefPrecomputeStatus st = analyzerService.getDomRefPrecomputeStatus(safe);
        if (st == null) {
            res.put("state", "none");
            return ResponseEntity.ok(res);
        }
        res.put("state", st.state);
        res.put("total", st.total);
        res.put("done", st.done);
        res.put("startedAt", st.startedAt);
        res.put("finishedAt", st.finishedAt);
        // 진행 중이면 현재까지, 끝났으면 총 소요 시간 (클라이언트가 시계 차이를 신경 쓰지 않도록 서버가 계산)
        long end = st.finishedAt > 0 ? st.finishedAt : System.currentTimeMillis();
        res.put("elapsedMs", st.startedAt > 0 ? end - st.startedAt : 0L);
        res.put("budgetExceeded", st.budgetExceeded);
        if (st.budgetSeconds > 0) res.put("budgetSeconds", st.budgetSeconds);
        if (st.message != null) res.put("message", st.message);
        return ResponseEntity.ok(res);
    }

    // ── Dominator Tree 행 클릭 시점 lazy on-demand 참조 추출 (SSE 스트리밍) ─────
    // path2gc (incoming) → SSE "incoming" 이벤트 전송 → show_retained_set (outgoing)
    // → SSE "outgoing" 이벤트 전송 → SSE "done" 이벤트 → 연결 종료.
    // 클라이언트 disconnect 즉시 abort 가능; 동시 요청은 파일별 Semaphore(2) 제한.
    @GetMapping(value = "/api/dominator-refs/{filename:.+}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @ResponseBody
    public SseEmitter dominatorRefsSse(@PathVariable String filename,
                                        @RequestParam("address") String address,
                                        java.security.Principal principal) {
        SseEmitter emitter = new SseEmitter(200_000L); // 90s×2 + 여유
        // MAT 는 별도 스레드에서 돈다 — 수행자는 요청 스레드에서 잡아 둔다
        final String by = AuthUtil.who(principal);

        // 사전 검증 (동기)
        final String safe;
        try {
            safe = FilenameValidator.validate(filename);
        } catch (IllegalArgumentException e) {
            sendDomRefError(emitter, e.getMessage());
            return emitter;
        }
        if (address == null || !address.matches("0x[0-9a-fA-F]+")) {
            sendDomRefError(emitter, "유효하지 않은 객체 주소");
            return emitter;
        }

        final String addrHex   = address.substring(2);
        final String cacheKey  = safe + ":" + address;
        final String addrFinal = address;

        // 클린업 리소스 추적 (onTimeout/onError 와 finally 블록 중 1회만 실행)
        AtomicBoolean cleaned    = new AtomicBoolean(false);
        AtomicReference<Semaphore> semRef    = new AtomicReference<>();
        AtomicReference<File>      workDirRef = new AtomicReference<>();

        Runnable cleanup = () -> {
            if (cleaned.compareAndSet(false, true)) {
                Semaphore s = semRef.get();
                if (s != null) s.release();
                File dir = workDirRef.get();
                if (dir != null) {
                    try { analyzerService.deleteDirectoryPublic(dir); }
                    catch (Exception cleanupErr) { logger.warn("[MAT lazy] 작업 디렉토리 정리 실패 ({}): {}", dir, cleanupErr.toString()); }
                }
            }
        };
        emitter.onTimeout(cleanup);
        emitter.onError(e -> cleanup.run());

        Thread t = new Thread(() -> {
            try {
                // (1) 사이드카(사전계산) HIT → MAT 호출 0회로 즉시 반환
                Map<String, List<com.heapdump.analyzer.model.DominatorRefEntry>> pre =
                        analyzerService.getPrecomputedRefs(safe, addrFinal);
                if (pre != null) {
                    emitter.send(SseEmitter.event().name("incoming")
                            .data(pre.getOrDefault("incoming", Collections.emptyList()), MediaType.APPLICATION_JSON));
                    emitter.send(SseEmitter.event().name("outgoing")
                            .data(pre.getOrDefault("outgoing", Collections.emptyList()), MediaType.APPLICATION_JSON));
                    emitter.send(SseEmitter.event().name("done").data("{}"));
                    emitter.complete();
                    logger.info("[Dominator Refs SSE] sidecar-hit {} for {}", addrFinal, safe);
                    return;
                }

                // (2) 인메모리 LRU 캐시 HIT
                Map<String, Object> hit = DOM_REF_CACHE.get(cacheKey);
                if (hit != null) {
                    emitter.send(SseEmitter.event().name("incoming")
                            .data(hit.get("incoming"), MediaType.APPLICATION_JSON));
                    emitter.send(SseEmitter.event().name("outgoing")
                            .data(hit.get("outgoing"), MediaType.APPLICATION_JSON));
                    emitter.send(SseEmitter.event().name("done").data("{}"));
                    emitter.complete();
                    logger.info("[Dominator Refs SSE] cache-hit {} for {}", addrFinal, safe);
                    return;
                }

                // (3) lazy MAT 경로 — 분석 결과 캐시 + 결과 디렉토리 확인
                HeapAnalysisResult cachedResult = analyzerService.getCachedResult(safe);
                if (cachedResult == null) {
                    sendDomRefError(emitter, "분석 결과 캐시 없음 — 재분석 필요");
                    return;
                }
                File resultDir = analyzerService.resultDirectoryPublic(safe);
                if (!resultDir.exists()) {
                    sendDomRefError(emitter, "결과 디렉토리 없음");
                    return;
                }

                // 여기까지 왔다면 사전계산·LRU 캐시 모두 MISS → 반드시 MAT 를 돈다(수 초~수십 초).
                // 클라이언트가 스피너/경과 시간 표시를 시작하도록 알린다. 슬롯 대기도 체감 시간에
                // 포함되므로 Semaphore 획득 **전에** 보낸다.
                emitter.send(SseEmitter.event().name("lazy").data("{}"));

                // 파일별 동시 MAT 쿼리 Semaphore (최대 2 클릭)
                Semaphore sem = DOM_SEMAPHORES.computeIfAbsent(safe, k -> new Semaphore(2));
                if (!sem.tryAcquire(10, TimeUnit.SECONDS)) {
                    sendDomRefError(emitter, "서버가 바쁩니다 — 잠시 후 재시도하세요");
                    return;
                }
                semRef.set(sem);

                File sourceHprof = analyzerService.resolveSourceHprof(safe);
                if (sourceHprof == null) {
                    sendDomRefError(emitter, "원본 hprof 파일을 찾을 수 없습니다");
                    return;
                }
                String base = analyzerService.dumpBaseName(safe);

                // 요청별 격리 부모 디렉토리 + in/out 하위 (index/hprof symlink, zip 충돌 방지 + 병렬)
                File refWorkDir = new File(resultDir,
                        ".dom_ref_" + addrHex + "_" + System.currentTimeMillis());
                refWorkDir.mkdirs();
                workDirRef.set(refWorkDir);
                File inDir  = new File(refWorkDir, "in");
                File outDir = new File(refWorkDir, "out");
                File inHprof  = analyzerService.linkMatInputs(inDir,  resultDir, sourceHprof, base);
                File outHprof = analyzerService.linkMatInputs(outDir, resultDir, sourceHprof, base);

                // 동시 MAT 한도 도달 시(분석 등 진행 중) 사용자에게 대기 안내 — 사이드카 HIT 는 이 경로 전에 즉시 응답
                if (analyzerService.isMatThrottled()) {
                    emitter.send(SseEmitter.event().name("waiting")
                            .data(Map.of("message", "다른 분석이 진행 중입니다 — 잠시 대기 중... (메모리 보호)"),
                                    MediaType.APPLICATION_JSON));
                }

                // 캐시 MISS 로 실제 MAT 를 도는 경우만 감사 로그(수 초~수십 초 MAT 점유). address 는 위에서 16진 검증됨
                logger.info("[Dominator Refs SSE] action=mat-query file={} address={} by={}", safe, addrFinal, by);

                // 1) Incoming(path2gc) + 2) Outgoing(show_retained_set) 병렬 실행
                CompletableFuture<List<com.heapdump.analyzer.model.DominatorRefEntry>> inF =
                        CompletableFuture.supplyAsync(() -> {
                            try {
                                analyzerService.runMatSingleQuery(inHprof.getAbsolutePath(), inDir,
                                        "path2gc " + addrFinal, 90L);
                                File z = new File(inDir, base + "_Query.zip");
                                return z.exists()
                                        ? analyzerService.getParser().parseRefZipPath2gc(z, 50)
                                        : Collections.<com.heapdump.analyzer.model.DominatorRefEntry>emptyList();
                            } catch (Exception e) { throw new CompletionException(e); }
                        }, LAZY_POOL);
                CompletableFuture<List<com.heapdump.analyzer.model.DominatorRefEntry>> outF =
                        CompletableFuture.supplyAsync(() -> {
                            try {
                                analyzerService.runMatSingleQuery(outHprof.getAbsolutePath(), outDir,
                                        "show_retained_set " + addrFinal, 90L);
                                File z = new File(outDir, base + "_Query.zip");
                                return z.exists()
                                        ? analyzerService.getParser().parseRefZipRetained(z, 50)
                                        : Collections.<com.heapdump.analyzer.model.DominatorRefEntry>emptyList();
                            } catch (Exception e) { throw new CompletionException(e); }
                        }, LAZY_POOL);

                // incoming 먼저 전송 (클라이언트가 즉시 렌더), outgoing 은 병렬 진행 후 전송
                List<com.heapdump.analyzer.model.DominatorRefEntry> incoming = inF.get();
                emitter.send(SseEmitter.event().name("incoming")
                        .data(incoming, MediaType.APPLICATION_JSON));

                List<com.heapdump.analyzer.model.DominatorRefEntry> outgoing = outF.get();
                emitter.send(SseEmitter.event().name("outgoing")
                        .data(outgoing, MediaType.APPLICATION_JSON));

                // 캐시에 저장
                Map<String, Object> result = new HashMap<>();
                result.put("incoming", incoming);
                result.put("outgoing", outgoing);
                DOM_REF_CACHE.put(cacheKey, result);

                emitter.send(SseEmitter.event().name("done").data("{}"));
                emitter.complete();
                logger.info("[Dominator Refs SSE] {} incoming={}, outgoing={} for {}",
                        addrFinal, incoming.size(), outgoing.size(), safe);

            } catch (IllegalStateException ise) {
                // 클라이언트 disconnect (정상)
                logger.debug("[Dominator Refs SSE] client disconnected ({}): {}", addrFinal, ise.getMessage());
            } catch (Exception e) {
                logger.error("[Dominator Refs SSE] 추출 실패 (filename={}, addr={}): {}",
                        filename, addrFinal, e.getMessage(), e);
                sendDomRefError(emitter, PublicErrors.text(logger, "참조 추출 실패", e));   // 전송 실패는 헬퍼가 흡수·기록한다
            } finally {
                cleanup.run();
            }
        });
        t.setDaemon(true);
        t.setName("dom-refs-" + addrHex);
        t.start();

        return emitter;
    }

    private static void sendDomRefError(SseEmitter emitter, String msg) {
        try {
            emitter.send(SseEmitter.event().name("refs-error")
                    .data(Map.of("error", msg), MediaType.APPLICATION_JSON));
            emitter.complete();
        } catch (Exception e) {
            logger.debug("[Dominator Refs SSE] 오류 이벤트 전송 실패(클라이언트 disconnect 추정): {}", e.toString());
        }
    }

    // ─── ClassLoader 로드 클래스 목록 SSE ─────────────────────────────────────────
    // 2단계 접근: ① classloaderexplorerquery로 MAT 내부 classLoaderId(정수) 추출
    //            ② OQL "SELECT * FROM java.lang.Class c WHERE c implements IClass and c.@classLoaderId = <id>"
    // @classLoaderAddress 는 InstanceImpl에 없고 ClassImpl 전용. HEX 리터럴도 OQL 문법 오류.
    // 결과를 SSE "classes" 이벤트로 스트리밍. DOM_REF_CACHE(키 suffix ":cl:")·DOM_SEMAPHORES 재사용.
    @GetMapping(value = "/api/classloader-classes/{filename:.+}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @ResponseBody
    public SseEmitter classLoaderClassesSse(@PathVariable String filename,
                                             @RequestParam("address") String address,
                                             java.security.Principal principal) {
        SseEmitter emitter = new SseEmitter(120_000L);
        final String by = AuthUtil.who(principal);

        final String safe;
        try {
            safe = FilenameValidator.validate(filename);
        } catch (IllegalArgumentException e) {
            sendClError(emitter, e.getMessage());
            return emitter;
        }
        if (address == null || !address.matches("0x[0-9a-fA-F]+")) {
            sendClError(emitter, "유효하지 않은 객체 주소");
            return emitter;
        }

        final String addrHex   = address.substring(2);
        final String cacheKey  = safe + ":cl:" + address;
        final String addrFinal = address;

        AtomicBoolean cleaned     = new AtomicBoolean(false);
        AtomicReference<Semaphore> semRef     = new AtomicReference<>();
        AtomicReference<File>      workDirRef = new AtomicReference<>();

        Runnable cleanup = () -> {
            if (cleaned.compareAndSet(false, true)) {
                Semaphore s = semRef.get();
                if (s != null) s.release();
                File dir = workDirRef.get();
                if (dir != null) {
                    try { analyzerService.deleteDirectoryPublic(dir); }
                    catch (Exception cleanupErr) { logger.warn("[MAT lazy] 작업 디렉토리 정리 실패 ({}): {}", dir, cleanupErr.toString()); }
                }
            }
        };
        emitter.onTimeout(cleanup);
        emitter.onError(e -> cleanup.run());

        Thread t = new Thread(() -> {
            try {
                // 캐시 HIT → 즉시 반환
                Map<String, Object> hit = DOM_REF_CACHE.get(cacheKey);
                if (hit != null) {
                    Map<String, Object> hitPayload = new java.util.LinkedHashMap<>();
                    hitPayload.put("classes", hit.get("classes"));
                    hitPayload.put("total", hit.get("total"));
                    emitter.send(SseEmitter.event().name("classes")
                            .data(hitPayload, MediaType.APPLICATION_JSON));
                    emitter.send(SseEmitter.event().name("done").data("{}"));
                    emitter.complete();
                    logger.info("[ClassLoader Classes SSE] cache-hit {} for {}", addrFinal, safe);
                    return;
                }

                HeapAnalysisResult cachedResult = analyzerService.getCachedResult(safe);
                if (cachedResult == null) {
                    sendClError(emitter, "분석 결과 캐시 없음 — 재분석 필요");
                    return;
                }
                File resultDir = analyzerService.resultDirectoryPublic(safe);
                if (!resultDir.exists()) {
                    sendClError(emitter, "결과 디렉토리 없음");
                    return;
                }

                Semaphore sem = DOM_SEMAPHORES.computeIfAbsent(safe, k -> new Semaphore(2));
                if (!sem.tryAcquire(10, TimeUnit.SECONDS)) {
                    sendClError(emitter, "서버가 바쁩니다 — 잠시 후 재시도하세요");
                    return;
                }
                semRef.set(sem);

                // sourceHprof 탐색 + 워킹 디렉토리(index/hprof symlink) — 공용 헬퍼
                File sourceHprof = analyzerService.resolveSourceHprof(safe);
                if (sourceHprof == null) {
                    sendClError(emitter, "원본 hprof 파일을 찾을 수 없습니다");
                    return;
                }
                String base = analyzerService.dumpBaseName(safe);
                File refWorkDir = new File(resultDir, ".cl_ref_" + addrHex + "_" + System.currentTimeMillis());
                workDirRef.set(refWorkDir);
                File workHprof = analyzerService.linkMatInputs(refWorkDir, resultDir, sourceHprof, base);

                // 동시 MAT 한도 도달 시 사용자에게 대기 안내
                if (analyzerService.isMatThrottled()) {
                    emitter.send(SseEmitter.event().name("cl-waiting")
                            .data(Map.of("message", "다른 분석이 진행 중입니다 — 잠시 대기 중... (메모리 보호)"),
                                    MediaType.APPLICATION_JSON));
                }

                // Step 1: classloaderexplorerquery HTML에서 target address에 해당하는 classLoaderId 추출.
                // extractClassLoaderIdNearAddress 가 addrHex를 포함하는 TR에서만 classLoaderId를
                // 읽으므로 부모 ClassLoader의 ID가 먼저 등장하는 문제를 회피한다.
                // (기존 m.find() 방식은 부모 ClassLoader의 classLoaderId를 잘못 추출하여 500개 반환 버그 유발)
                String clExplorerCmd = "org.eclipse.mat.inspections.classloaderexplorerquery " + addrFinal;
                logger.info("[ClassLoader Classes SSE] action=mat-query file={} address={} by={}", safe, addrFinal, by);
                analyzerService.runMatSingleQuery(workHprof.getAbsolutePath(), refWorkDir, clExplorerCmd, 30L);
                File explorerZip = new File(refWorkDir, base + "_Query.zip");
                long classLoaderId = analyzerService.getParser().extractClassLoaderIdNearAddress(explorerZip, addrHex);

                List<com.heapdump.analyzer.model.LoadedClassEntry> classes;
                long totalCount = -1;
                if (classLoaderId < 0) {
                    classes = Collections.emptyList();
                    logger.warn("[ClassLoader Classes SSE] classLoaderId 추출 실패 (addr={}, file={})", addrFinal, safe);
                } else {
                    // Step 2: classLoaderId로 해당 ClassLoader가 정의한 Java 클래스 목록 OQL 조회.
                    // SELECT * 사용 시 MAT가 Class Name/Shallow Heap/Retained Heap 3컬럼 테이블 생성.
                    // (SELECT c 는 컬럼이 1개뿐이라 parseClassLoaderClassesZip 파싱 실패)
                    String oql = "oql \"SELECT * FROM java.lang.Class c WHERE c implements"
                            + " org.eclipse.mat.snapshot.model.IClass and c.@classLoaderId = " + classLoaderId + "\"";
                    if (explorerZip.exists()) explorerZip.delete();
                    File queryZip = new File(refWorkDir, base + "_Query.zip");
                    analyzerService.runMatSingleQuery(workHprof.getAbsolutePath(), refWorkDir, oql, 90L);
                    if (queryZip.exists()) {
                        totalCount = analyzerService.getParser().extractTotalEntryCount(queryZip);
                        classes = analyzerService.getParser().parseClassLoaderClassesZip(queryZip, 500);
                    } else {
                        classes = Collections.emptyList();
                        logger.warn("[ClassLoader Classes SSE] OQL 결과 ZIP 없음 (addr={}, file={})", addrFinal, safe);
                    }
                }

                Map<String, Object> payload = new java.util.LinkedHashMap<>();
                payload.put("classes", classes);
                payload.put("total", totalCount);
                emitter.send(SseEmitter.event().name("classes")
                        .data(payload, MediaType.APPLICATION_JSON));

                Map<String, Object> cacheVal = new HashMap<>();
                cacheVal.put("classes", classes);
                cacheVal.put("total", totalCount);
                DOM_REF_CACHE.put(cacheKey, cacheVal);

                emitter.send(SseEmitter.event().name("done").data("{}"));
                emitter.complete();
                logger.info("[ClassLoader Classes SSE] {} classLoaderId={} classes={} total={} for {}", addrFinal, classLoaderId, classes.size(), totalCount, safe);

            } catch (IllegalStateException ise) {
                logger.debug("[ClassLoader Classes SSE] client disconnected ({}): {}", addrFinal, ise.getMessage());
            } catch (Exception e) {
                logger.error("[ClassLoader Classes SSE] 실패 (filename={}, addr={}): {}",
                        filename, addrFinal, e.getMessage(), e);
                sendClError(emitter, PublicErrors.text(logger, "클래스 목록 조회 실패", e));   // 전송 실패는 헬퍼가 흡수·기록한다
            } finally {
                cleanup.run();
            }
        });
        t.setDaemon(true);
        t.setName("cl-classes-" + addrHex);
        t.start();

        return emitter;
    }

    private static void sendClError(SseEmitter emitter, String msg) {
        try {
            emitter.send(SseEmitter.event().name("cl-error")
                    .data(Map.of("error", msg), MediaType.APPLICATION_JSON));
            emitter.complete();
        } catch (Exception e) {
            logger.debug("[ClassLoader Classes SSE] 오류 이벤트 전송 실패(클라이언트 disconnect 추정): {}", e.toString());
        }
    }

    // ─── 클래스 인스턴스 조회 SSE ─────────────────────────────────────────────
    // OQL "SELECT * FROM {className}" 실행 → 인스턴스 목록 반환
    // DOM_REF_CACHE(키 suffix ":inst:") · DOM_SEMAPHORES 재사용
    @GetMapping(value = "/api/class-instances/{filename:.+}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @ResponseBody
    public SseEmitter classInstancesSse(@PathVariable String filename,
                                         @RequestParam("className") String className,
                                         java.security.Principal principal) {
        SseEmitter emitter = new SseEmitter(120_000L);
        final String by = AuthUtil.who(principal);

        final String safe;
        try {
            safe = FilenameValidator.validate(filename);
        } catch (IllegalArgumentException e) {
            sendInstError(emitter, e.getMessage());
            return emitter;
        }
        if (className == null || className.isBlank() || className.length() > 512
                || !className.matches("[\\w.$\\[\\]]+")) {
            sendInstError(emitter, "유효하지 않은 클래스명");
            return emitter;
        }

        final String classNameFinal = className;
        final String cacheKey       = safe + ":inst:" + className;

        AtomicBoolean cleaned     = new AtomicBoolean(false);
        AtomicReference<Semaphore> semRef     = new AtomicReference<>();
        AtomicReference<File>      workDirRef = new AtomicReference<>();

        Runnable cleanup = () -> {
            if (cleaned.compareAndSet(false, true)) {
                Semaphore s = semRef.get();
                if (s != null) s.release();
                File dir = workDirRef.get();
                if (dir != null) {
                    try { analyzerService.deleteDirectoryPublic(dir); }
                    catch (Exception cleanupErr) { logger.warn("[MAT lazy] 작업 디렉토리 정리 실패 ({}): {}", dir, cleanupErr.toString()); }
                }
            }
        };
        emitter.onTimeout(cleanup);
        emitter.onError(e -> cleanup.run());

        String shortName = className.contains(".")
                ? className.substring(className.lastIndexOf('.') + 1) : className;
        Thread t = new Thread(() -> {
            try {
                // 캐시 HIT → 즉시 반환
                Map<String, Object> hit = DOM_REF_CACHE.get(cacheKey);
                if (hit != null) {
                    emitter.send(SseEmitter.event().name("instances")
                            .data(hit.get("instances"), MediaType.APPLICATION_JSON));
                    emitter.send(SseEmitter.event().name("done").data("{}"));
                    emitter.complete();
                    logger.info("[ClassInst SSE] cache-hit {} for {}", classNameFinal, safe);
                    return;
                }

                HeapAnalysisResult cachedResult = analyzerService.getCachedResult(safe);
                if (cachedResult == null) {
                    sendInstError(emitter, "분석 결과 캐시 없음 — 재분석 필요");
                    return;
                }
                File resultDir = analyzerService.resultDirectoryPublic(safe);
                if (!resultDir.exists()) {
                    sendInstError(emitter, "결과 디렉토리 없음");
                    return;
                }

                Semaphore sem = DOM_SEMAPHORES.computeIfAbsent(safe, k -> new Semaphore(2));
                if (!sem.tryAcquire(10, TimeUnit.SECONDS)) {
                    sendInstError(emitter, "서버가 바쁩니다 — 잠시 후 재시도하세요");
                    return;
                }
                semRef.set(sem);

                // sourceHprof 탐색 + 워킹 디렉토리(index/hprof symlink) — 공용 헬퍼
                File sourceHprof = analyzerService.resolveSourceHprof(safe);
                if (sourceHprof == null) {
                    sendInstError(emitter, "원본 hprof 파일을 찾을 수 없습니다");
                    return;
                }
                String base = analyzerService.dumpBaseName(safe);
                File refWorkDir = new File(resultDir, ".cl_inst_"
                        + shortName.replaceAll("[^a-zA-Z0-9]", "_") + "_" + System.currentTimeMillis());
                workDirRef.set(refWorkDir);
                File workHprof = analyzerService.linkMatInputs(refWorkDir, resultDir, sourceHprof, base);

                // 동시 MAT 한도 도달 시 사용자에게 대기 안내
                if (analyzerService.isMatThrottled()) {
                    emitter.send(SseEmitter.event().name("inst-waiting")
                            .data(Map.of("message", "다른 분석이 진행 중입니다 — 잠시 대기 중... (메모리 보호)"),
                                    MediaType.APPLICATION_JSON));
                }

                // OQL: SELECT * FROM {className}
                String oql = "oql \"SELECT * FROM " + classNameFinal + "\"";
                // className 은 위에서 [\w.$\[\]] 로 검증됨
                logger.info("[ClassInst SSE] action=mat-query file={} class={} by={}", safe, classNameFinal, by);
                analyzerService.runMatSingleQuery(workHprof.getAbsolutePath(), refWorkDir, oql, 90L);
                File queryZip = new File(refWorkDir, base + "_Query.zip");

                List<com.heapdump.analyzer.model.LoadedClassEntry> instances;
                if (queryZip.exists()) {
                    instances = analyzerService.getParser().parseClassLoaderClassesZip(queryZip, 200);
                } else {
                    instances = Collections.emptyList();
                    logger.warn("[ClassInst SSE] OQL 결과 ZIP 없음 (class={}, file={})", classNameFinal, safe);
                }

                emitter.send(SseEmitter.event().name("instances")
                        .data(instances, MediaType.APPLICATION_JSON));

                Map<String, Object> cacheVal = new HashMap<>();
                cacheVal.put("instances", instances);
                DOM_REF_CACHE.put(cacheKey, cacheVal);

                emitter.send(SseEmitter.event().name("done").data("{}"));
                emitter.complete();
                logger.info("[ClassInst SSE] {} instances={} for {}", classNameFinal, instances.size(), safe);

            } catch (IllegalStateException ise) {
                logger.debug("[ClassInst SSE] client disconnected ({}): {}", classNameFinal, ise.getMessage());
            } catch (Exception e) {
                logger.error("[ClassInst SSE] 실패 (filename={}, class={}): {}",
                        filename, classNameFinal, e.getMessage(), e);
                sendInstError(emitter, PublicErrors.text(logger, "인스턴스 조회 실패", e));   // 전송 실패는 헬퍼가 흡수·기록한다
            } finally {
                cleanup.run();
            }
        });
        t.setDaemon(true);
        t.setName("cl-inst-" + shortName.replaceAll("[^a-zA-Z0-9]", "_"));
        t.start();

        return emitter;
    }

    private static void sendInstError(SseEmitter emitter, String msg) {
        try {
            emitter.send(SseEmitter.event().name("inst-error")
                    .data(Map.of("error", msg), MediaType.APPLICATION_JSON));
            emitter.complete();
        } catch (Exception e) {
            logger.debug("[ClassInst SSE] 오류 이벤트 전송 실패(클라이언트 disconnect 추정): {}", e.toString());
        }
    }
}
