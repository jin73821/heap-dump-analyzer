package com.heapdump.analyzer.service;

import com.heapdump.analyzer.util.PublicErrors;
import com.heapdump.analyzer.util.StoreFiles;
import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.model.SosReportResult;
import com.heapdump.analyzer.model.entity.SosReportAnalysisEntity;
import com.heapdump.analyzer.model.entity.SosReportResultDetailEntity;
import com.heapdump.analyzer.parser.sosreport.SosAnalyzer;
import com.heapdump.analyzer.parser.sosreport.SosException;
import com.heapdump.analyzer.parser.sosreport.SosLineReader;
import com.heapdump.analyzer.parser.sosreport.SosLogScanner;
import com.heapdump.analyzer.parser.sosreport.SosResultCodec;
import com.heapdump.analyzer.parser.sosreport.SosTree;
import com.heapdump.analyzer.repository.SosReportAnalysisRepository;
import com.heapdump.analyzer.repository.SosReportResultDetailRepository;
import com.heapdump.analyzer.util.FilenameValidator;
import com.heapdump.analyzer.util.SafeArchive;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;

/**
 * RHEL sosreport 등록·분석·결과 보관·원문 열람(2026-12-23). {@code ThreadDumpAnalyzerService} 의 구조를 따른다 — 자체 저장소
 * ({@code sosreport.directory}), 1스레드 실행기, 진행은 {@link #getStatus} 폴링, 결과 JSON 은 DB.
 *
 * <h3>푼 트리는 남기지 않는다</h3>
 * 분석 중에만 {@code tmp/sos-<uuid>/} 에 풀고 성공·실패·취소·시간 초과 어느 경우든 {@code finally} 에서 지운다.
 * 재기동으로 남은 것은 {@link #cleanTmp} 가 기동 직후 지운다. 원문 열람·찾기는 <b>원본 압축본을 그때그때 훑어</b> 읽는다 —
 * xz 는 임의 접근이 안 되어 요청마다 처음부터 풀지만(수 초) 디스크를 쓰지 않는다.
 *
 * <h3>원문 열람이 읽는 범위</h3>
 * 읽을 수 있는 경로는 분석 때 저장한 엔트리 색인에 있는 일반 파일뿐이다. 경로를 파일 시스템에 대고 풀지 않는다
 * (아카이브 안의 이름과 글자 그대로 비교) — 경로 조작으로 서버 파일을 읽을 길이 없다.
 *
 * <p>분석이 실패해도 행이 ANALYZING 에 남지 않게 하는 네 겹(Throwable 포착·대기 중 취소·기동 복구·상태 조회 교정)은 스레드 덤프와 같다.
 */
@Service
public class SosReportAnalyzerService {

    private static final Logger logger = LoggerFactory.getLogger(SosReportAnalyzerService.class);
    private static final int MAX_FILENAME_LEN = 480;   // ai_insights.filename(500) − "__sosreport__:" 접두 여유
    private static final int RESULT_CACHE = 2;
    private static final int INDEX_MAX = 60_000;
    /** 찾기가 한 파일에서 읽는 양 상한 — 넘는 파일은 앞부분만 본다. */
    private static final long SEARCH_FILE_MAX = 256L * 1024 * 1024;
    static final int SEARCH_QUERY_MIN = 2, SEARCH_QUERY_MAX = 200;

    private final HeapDumpConfig config;
    private final SosReportAnalysisRepository repository;
    private final SosReportResultDetailRepository detailRepository;
    private final LlmConfigService llmConfig;
    private final AiInsightManager aiInsight;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "sosreport-analyzer");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, JobProgress> jobs = new ConcurrentHashMap<>();
    private final Map<String, SosReportResult> resultCache = Collections.synchronizedMap(
            new LinkedHashMap<>(4, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, SosReportResult> e) { return size() > RESULT_CACHE; }
            });
    /** 파일별 색인(경로 → 엔트리) — 원문 요청마다 1~2MB JSON 을 다시 풀지 않게. */
    private final Map<String, Map<String, SafeArchive.Entry>> indexCache = Collections.synchronizedMap(
            new LinkedHashMap<>(4, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, Map<String, SafeArchive.Entry>> e) { return size() > RESULT_CACHE; }
            });
    /** 아카이브를 통째로 훑는 요청(원문·찾기)은 동시에 2건까지 — 요청마다 xz 해제 메모리를 쓴다. */
    private final Semaphore scanSlots = new Semaphore(2);
    private final Semaphore searchSlot = new Semaphore(1);

    /** 진행 상태(파일별). */
    public static final class JobProgress {
        public volatile long bytes, totalBytes;
        public volatile int entries;
        public volatile String phase = "queued";
        public final long startedAt = System.currentTimeMillis();
        volatile Future<?> future;
    }

    /** 업로드 거부 — 컨트롤러가 {@code {success:false, code, error}} 와 HTTP 상태로 바꾼다. */
    public static class UploadRejectedException extends RuntimeException implements com.heapdump.analyzer.util.UserFacing {
        private final String code;
        private final int httpStatus;
        public UploadRejectedException(String code, int httpStatus, String message) {
            super(message);
            this.code = code;
            this.httpStatus = httpStatus;
        }
        public String code() { return code; }
        public int httpStatus() { return httpStatus; }
    }

    /** 지금은 처리할 수 없는 요청(찾기가 이미 돌고 있음 등) — API 는 409/429 로 답한다. */
    public static class BusyException extends RuntimeException implements com.heapdump.analyzer.util.UserFacing {
        public BusyException(String message) { super(message); }
    }

    /** 업로드 본문을 임시 파일에 쓰는 동작(컨트롤러의 {@code MultipartFile::transferTo}). */
    public interface UploadBody {
        void transferTo(File dest) throws IOException;
    }

    public SosReportAnalyzerService(HeapDumpConfig config,
                                    SosReportAnalysisRepository repository,
                                    SosReportResultDetailRepository detailRepository,
                                    LlmConfigService llmConfig,
                                    AiInsightManager aiInsight) {
        this.config = config;
        this.repository = repository;
        this.detailRepository = detailRepository;
        this.llmConfig = llmConfig;
        this.aiInsight = aiInsight;
    }

    @PreDestroy
    public void shutdown() { executor.shutdownNow(); }

    // ── 경로·검증 ────────────────────────────────────────────────

    public File dumpFilesDir() { return new File(config.getSosReportDumpFilesDirectory()); }

    public File tmpDir() { return new File(config.getSosReportTmpDirectory()); }

    public File fileOf(String safeFilename) { return new File(dumpFilesDir(), safeFilename); }

    public String validateFilename(String filename) {
        String safe = FilenameValidator.validateSafe(filename);
        if (safe.length() > MAX_FILENAME_LEN) throw new IllegalArgumentException("파일명이 너무 깁니다(최대 " + MAX_FILENAME_LEN + "자)");
        return safe;
    }

    public static String insightKey(String filename) { return "__sosreport__:" + filename; }

    public long maxFileBytes() { return config.getSosReportMaxFileBytes(); }

    private SafeArchive.Limits limits() {
        return new SafeArchive.Limits(config.getSosReportExtractMaxBytes(), config.getSosReportExtractMaxEntries(),
                config.getSosReportExtractMaxFileBytes(), config.getSosReportXzMemoryKb(), INDEX_MAX);
    }

    /**
     * sosreport 인가 — tar(.xz/.gz/.bz2)이고 안에 {@code sos_commands/}·{@code sos_reports/}·{@code sos_logs/}·{@code version.txt} 중
     * 하나가 있다. 이름이 아니라 내용으로 본다. 처음 나오는 표지에서 끝낸다.
     */
    public boolean looksLikeSosReport(File f) {
        try {
            SafeArchive.Format fmt = SafeArchive.detect(f);
            if (fmt == SafeArchive.Format.ZIP || fmt == SafeArchive.Format.UNKNOWN) return false;
            boolean[] found = {false};
            int[] seen = {0};
            SafeArchive.scan(f, config.getSosReportXzMemoryKb(), (e, in) -> {
                String p = e.path();
                if (p.startsWith("sos_commands/") || p.equals("sos_commands") || p.startsWith("sos_reports/") || p.equals("sos_reports")
                        || p.startsWith("sos_logs/") || p.equals("sos_logs") || p.equals("version.txt")) {
                    found[0] = true;
                    return false;
                }
                return ++seen[0] < config.getSosReportExtractMaxEntries();
            });
            return found[0];
        } catch (IOException | RuntimeException e) {
            logger.debug("[SosReport] 형식 판별 실패 file={} — {}", f.getName(), e.toString());
            return false;
        }
    }

    // ── 업로드·등록 ─────────────────────────────────────────────

    /**
     * 업로드 한 건을 받아 저장소에 넣는다 — 임시 파일에 받아 형식을 확인한 뒤에만 {@code dumpfiles/} 로 옮긴다.
     * @throws UploadRejectedException 크기 초과(413)·이름 중복(409)·sosreport 아님(400)
     */
    public SosReportAnalysisEntity storeUpload(String originalFilename, long size, UploadBody body, String who) throws IOException {
        String safe = validateFilename(originalFilename);
        long max = config.getSosReportMaxFileBytes();
        if (size > max) throw new UploadRejectedException("TOO_LARGE", 413, "sosreport 상한(" + (max >> 20) + " MB)을 넘는 파일입니다.");
        File target = fileOf(safe);
        if (target.exists()) throw new UploadRejectedException("DUPLICATE_NAME", 409, "같은 이름의 sosreport 가 이미 있습니다: " + safe);
        File tmpDir = tmpDir();
        if (!tmpDir.mkdirs() && !tmpDir.isDirectory()) throw new IOException("임시 디렉토리를 만들 수 없습니다: " + tmpDir);
        File tmp = new File(tmpDir, UUID.randomUUID() + ".part");
        try {
            body.transferTo(tmp);
            if (tmp.length() == 0) throw new UploadRejectedException("EMPTY", 400, "빈 파일입니다.");
            if (tmp.length() > max) throw new UploadRejectedException("TOO_LARGE", 413, "sosreport 상한(" + (max >> 20) + " MB)을 넘는 파일입니다.");
            if (!looksLikeSosReport(tmp)) {
                throw new UploadRejectedException("NOT_SOSREPORT", 400,
                        "sosreport 아카이브가 아닙니다. sos report 가 만든 tar.xz / tar.gz / tar.bz2 파일을 올리세요.");
            }
            moveIntoStore(tmp, target, safe);
        } finally {
            if (tmp.exists() && !tmp.delete()) logger.warn("[SosReport] 임시 파일 삭제 실패: {}", tmp);
        }
        return register(safe, target.length(), who, null, "upload");
    }

    private void moveIntoStore(File tmp, File target, String safe) throws IOException {
        File dir = dumpFilesDir();
        if (!dir.mkdirs() && !dir.isDirectory()) throw new IOException("저장 디렉토리를 만들 수 없습니다: " + dir);
        try {
            StoreFiles.moveNoReplace(tmp.toPath(), target.toPath());      // 동시에 같은 이름이 올라오면 뒤쪽이 진다
        } catch (FileAlreadyExistsException e) {
            throw new UploadRejectedException("DUPLICATE_NAME", 409, "같은 이름의 sosreport 가 이미 있습니다: " + safe);
        }
    }

    /** 원격에서 받아 이미 {@code dumpfiles/} 에 놓인 파일을 등록한다({@code RemoteDumpService}). */
    public SosReportAnalysisEntity registerTransferred(String safeFilename, long size, String who, String sourceServer) {
        // 전송은 수행자를 넘기지 않는다(전송 로그·[Transfer] 감사 로그가 갖고 있다) — 빈 값 대신 system 으로 남긴다
        return register(safeFilename, size, who == null ? "system" : who, sourceServer, "remote");
    }

    /**
     * 다른 저장소에 있는 파일을 sosreport 로 편입한다(Files 의 파일 분류) — 형식 확인 → 이동 → 등록.
     * 형식 확인이 이동보다 먼저라, 거부되면 파일은 원래 자리에 그대로 있다. 원 저장소의 기록 정리는 호출자(컨트롤러)가 한다.
     *
     * @throws IllegalArgumentException sosreport 가 아니거나 크기 상한을 넘음
     * @throws IllegalStateException    sosreport 저장소에 같은 이름이 이미 있음
     */
    public SosReportAnalysisEntity adoptFile(File source, String who, String sourceServer) throws IOException {
        String safe = validateFilename(source.getName());
        File target = fileOf(safe);
        if (target.exists()) throw new IllegalStateException("sosreport 저장소에 같은 이름의 파일이 이미 있습니다: " + safe);
        long max = config.getSosReportMaxFileBytes();
        if (source.length() > max) throw new IllegalArgumentException("sosreport 상한(" + (max >> 20) + " MB)을 넘는 파일입니다.");
        if (!looksLikeSosReport(source)) {
            throw new IllegalArgumentException("sos report 가 만든 아카이브가 아닙니다. sosreport 로 분류할 수 없습니다.");
        }
        try {
            moveIntoStore(source, target, safe);
        } catch (UploadRejectedException e) {   // 확인과 이동 사이에 같은 이름이 들어왔다
            throw new IllegalStateException(e.getMessage(), e);
        }
        return register(safe, target.length(), who, sourceServer, "adopt");
    }

    private SosReportAnalysisEntity register(String safeFilename, long size, String who, String sourceServer, String source) {
        SosReportAnalysisEntity e = repository.findByFilename(safeFilename).orElseGet(SosReportAnalysisEntity::new);
        // 같은 이름 파일이 없을 때만 들어오므로 늘 새 파일이다 — 파일 없이 남은 옛 기록의 결과를 붙이지 않는다
        if (e.getId() != null) forgetAnalysis(e, source);
        e.setFilename(safeFilename);
        e.setStatus(SosReportAnalysisEntity.STATUS_NOT_ANALYZED);
        e.setFileSize(size);
        e.setFileDeleted(false);
        e.setUploadedBy(who);
        e.setSourceServer(trunc(sourceServer, 100));
        e = repository.save(e);
        logger.info("[SosReport] action=register source={} file={} size={} server={} by={}", source, safeFilename, size, e.getSourceServer(), who);
        return e;
    }

    /** 옛 분석의 흔적(상세·색인·AI 해석·요약 컬럼)을 지운다. */
    private void forgetAnalysis(SosReportAnalysisEntity e, String why) {
        String fn = e.getFilename();
        resultCache.remove(fn);
        indexCache.remove(fn);
        detailRepository.deleteByFilename(fn);
        aiInsight.deleteAiInsight(insightKey(fn));
        clearSummary(e);
        e.setErrorCode(null);
        e.setErrorMessage(null);
        logger.info("[SosReport] action=forget-analysis file={} reason={} by=system", fn, why);
    }

    /** ⚠ 요약 컬럼을 추가하면 여기에도 넣는다. */
    private static void clearSummary(SosReportAnalysisEntity e) {
        e.setHostname(null);
        e.setOsRelease(null);
        e.setKernel(null);
        e.setCollectedAt(null);
        e.setSeverity(null);
        e.setFindingCount(null);
        e.setEntryCount(null);
        e.setExtractedBytes(null);
        e.setRuleset(null);
        e.setAnalysisTimeMs(null);
        e.setAnalyzedAt(null);
    }

    /** 디스크와 DB 를 맞춘다(목록 화면) — 새 파일은 등록하고, 사라진 파일은 표시한다. */
    public synchronized List<SosReportAnalysisEntity> syncWithDisk() {
        File[] files = dumpFilesDir().listFiles();
        Map<String, SosReportAnalysisEntity> byName = new LinkedHashMap<>();
        for (SosReportAnalysisEntity e : repository.findAllByOrderByCreatedAtDesc()) byName.put(e.getFilename(), e);
        if (files != null) {
            for (File f : files) {
                if (!f.isFile() || f.getName().startsWith(".")) continue;
                try {
                    SosReportAnalysisEntity e = byName.get(f.getName());
                    if (e == null) {
                        e = new SosReportAnalysisEntity();
                        e.setFilename(f.getName());
                        e.setFileSize(f.length());
                        e = repository.save(e);
                        logger.info("[SosReport] action=register source=disk file={} size={} by=system", f.getName(), f.length());
                    } else if (e.isFileDeleted()) {
                        // 크기가 기록과 다르면 다른 파일이다 — 옛 결과를 붙인 채 보이면 안 된다
                        if (e.getFileSize() == null || e.getFileSize() != f.length()) {
                            forgetAnalysis(e, "reappeared");
                            e.setStatus(SosReportAnalysisEntity.STATUS_NOT_ANALYZED);
                            e.setFileSize(f.length());
                        }
                        e.setFileDeleted(false);
                        e = repository.save(e);
                    }
                    byName.put(e.getFilename(), e);
                } catch (DataIntegrityViolationException dup) {
                    logger.debug("[SosReport] 동시 등록 흡수 file={} — {}", f.getName(), dup.getMessage());
                } catch (RuntimeException ex) {
                    logger.warn("[SosReport] action=sync-failed file={} — {}", f.getName(), ex.toString());
                }
            }
        }
        for (SosReportAnalysisEntity e : byName.values()) {
            if (!e.isFileDeleted() && !fileOf(e.getFilename()).isFile()) {
                try {
                    e.setFileDeleted(true);
                    repository.save(e);
                } catch (RuntimeException ex) {
                    logger.warn("[SosReport] action=sync-failed file={} — {}", e.getFilename(), ex.toString());
                }
            }
        }
        return repository.findAllByOrderByCreatedAtDesc();
    }

    public List<SosReportAnalysisEntity> history() { return repository.findAllByOrderByCreatedAtDesc(); }

    public Optional<SosReportAnalysisEntity> find(String safeFilename) { return repository.findByFilename(safeFilename); }

    // ── 분석 ────────────────────────────────────────────────────

    public boolean isAnalyzing(String safeFilename) {
        JobProgress p = jobs.get(safeFilename);
        return p != null && p.future != null && !p.future.isDone();
    }

    /** 분석 제출 — 이미 진행 중이면 그 상태를 돌려준다. 파일이 없으면 IllegalArgumentException. */
    public synchronized JobProgress submitAnalysis(String safeFilename, String who) {
        if (isAnalyzing(safeFilename)) return jobs.get(safeFilename);
        File f = fileOf(safeFilename);
        if (!f.isFile()) throw new IllegalArgumentException("sosreport 파일이 없습니다: " + safeFilename);
        SosReportAnalysisEntity e = repository.findByFilename(safeFilename).orElseGet(() -> {
            SosReportAnalysisEntity n = new SosReportAnalysisEntity();
            n.setFilename(safeFilename);
            return n;
        });
        e.setFileSize(f.length());
        e.setFileDeleted(false);
        e.setStatus(SosReportAnalysisEntity.STATUS_ANALYZING);
        e.setErrorCode(null);
        e.setErrorMessage(null);
        if (e.getUploadedBy() == null) e.setUploadedBy(who);
        repository.save(e);
        JobProgress p = new JobProgress();
        p.totalBytes = f.length();
        jobs.put(safeFilename, p);
        // 수행자는 요청 스레드에서 잡아 넘긴다 — 실행기 스레드에는 인증 정보가 없다
        p.future = executor.submit(() -> runAnalysis(safeFilename, p, who));
        logger.info("[SosReport] action=analyze-submit file={} size={} by={}", safeFilename, f.length(), who);
        return p;
    }

    private void runAnalysis(String filename, JobProgress p, String who) {
        long t0 = System.currentTimeMillis();
        File work = null;
        try {
            SosReportAnalysisEntity e = repository.findByFilename(filename).orElse(null);
            if (e == null) return;       // 제출과 실행 사이에 삭제됐다
            final int timeoutMin = config.getSosReportAnalysisTimeoutMinutes();
            final long timeoutAt = t0 + timeoutMin * 60_000L;
            SosLogScanner.Checkpoint checkpoint = () -> {
                if (System.currentTimeMillis() > timeoutAt) throw new SosException("TIMEOUT", "분석 시간 상한(" + timeoutMin + "분)을 넘었습니다.");
                if (Thread.currentThread().isInterrupted()) throw new SosException("CANCELLED", "분석이 취소되었습니다.");
            };
            File archive = fileOf(filename);
            File tmp = tmpDir();
            if (!tmp.mkdirs() && !tmp.isDirectory()) throw new IOException("임시 디렉토리를 만들 수 없습니다: " + tmp);
            long free = tmp.getUsableSpace();
            long need = config.getSosReportExtractMinFreeBytes();
            if (free < need) {
                throw new SosException("NO_SPACE", "해제할 디스크 여유가 부족합니다(남은 " + (free >> 20) + " MB, 필요 " + (need >> 20) + " MB).");
            }
            work = new File(tmp, "sos-" + UUID.randomUUID());

            p.phase = "extracting";
            SafeArchive.Report rep;
            try {
                rep = SafeArchive.extract(archive, work, limits(), (bytes, entries) -> {
                    p.bytes = bytes;
                    p.entries = entries;
                    checkpoint.check();
                });
            } catch (SafeArchive.LimitExceededException ex) {
                throw new SosException("EXTRACT_LIMIT", ex.getMessage());
            } catch (org.tukaani.xz.MemoryLimitException ex) {
                throw new SosException("XZ_MEMORY", "xz 해제에 필요한 메모리가 상한(sosreport.extract.xz-memory-kb)을 넘습니다.");
            }
            p.bytes = rep.bytes;
            p.entries = rep.files + rep.dirs + rep.links;
            SosTree tree = new SosTree(work);
            if (!tree.isFile("version.txt") && tree.list("sos_commands").isEmpty() && tree.list("sos_reports").isEmpty()) {
                throw new SosException("NOT_SOSREPORT", "sosreport 구조(sos_commands/·version.txt)를 찾지 못했습니다.");
            }

            p.phase = "analyzing";
            SosReportResult r = SosAnalyzer.analyze(tree, rep, checkpoint);

            if (config.isSosReportXsosEnabled()) {
                p.phase = "xsos";
                r.setXsos(XsosRunner.run(config.getSosReportXsosPath(), config.getSosReportXsosArgs(), work,
                        config.getSosReportXsosTimeoutSeconds(), config.getSosReportXsosBwrapPath()));
                checkpoint.check();
            }

            p.phase = "saving";
            r.getMeta().setAnalysisMs(System.currentTimeMillis() - t0);
            String json = SosResultCodec.toJsonCapped(r);
            String index = SosResultCodec.indexToJson(rep);
            SosReportResultDetailEntity d = detailRepository.findByFilename(filename).orElseGet(SosReportResultDetailEntity::new);
            d.setFilename(filename);
            d.setResultJson(json);
            d.setEntryIndexJson(index);
            detailRepository.save(d);
            // 이전 분석의 AI 해석은 새 결과와 맞지 않는다
            aiInsight.deleteAiInsight(insightKey(filename));
            applySummary(e, r);
            e.setStatus(SosReportAnalysisEntity.STATUS_SUCCESS);
            e.setErrorCode(null);
            e.setErrorMessage(null);
            e.setAnalysisTimeMs(System.currentTimeMillis() - t0);
            e.setAnalyzedAt(LocalDateTime.now());
            repository.save(e);
            resultCache.put(filename, r);
            indexCache.remove(filename);
            p.phase = "done";
            logger.info("[SosReport] action=analyze-done file={} entries={} extracted={}B findings={} severity={} xsos={} "
                            + "skippedLarge={} ruleFailures={} elapsed={}ms json={}B index={}B by={}",
                    filename, p.entries, rep.bytes, r.getFindings().size(), r.getKpi().getSeverity(),
                    r.getXsos() == null ? "off" : r.getXsos().getStatus(), rep.skippedLarge, r.getDiagnostics().getRuleFailures().size(),
                    e.getAnalysisTimeMs(), json.length(), index.length(), who);
        } catch (SosException ex) {
            Thread.interrupted();    // 취소로 세워진 인터럽트 플래그를 내린다 — 남아 있으면 아래 DB 저장이 실패한다
            fail(filename, ex.code(), ex.getMessage(), p, t0, who, null);
        } catch (IOException ex) {
            boolean cancelled = Thread.interrupted();
            if (cancelled) fail(filename, "CANCELLED", "분석이 취소되었습니다.", p, t0, who, null);
            else fail(filename, "IO_ERROR", PublicErrors.text(logger, "아카이브를 읽지 못했습니다", ex), p, t0, who, ex);
        } catch (OutOfMemoryError ex) {
            resultCache.clear();
            indexCache.clear();
            Thread.interrupted();
            fail(filename, "OUT_OF_MEMORY", "메모리가 부족해 분석하지 못했습니다.", p, t0, who, ex);
        } catch (Throwable ex) {
            boolean cancelled = Thread.interrupted();
            if (cancelled) fail(filename, "CANCELLED", "분석이 취소되었습니다.", p, t0, who, null);
            else fail(filename, "INTERNAL", PublicErrors.text(logger, "내부 오류로 분석하지 못했습니다", ex), p, t0, who, ex);
        } finally {
            // 푼 트리는 어떤 경우에도 남기지 않는다
            boolean wasInterrupted = Thread.interrupted();
            if (work != null && !SafeArchive.deleteTree(work)) {
                logger.warn("[SosReport] action=cleanup-failed dir={} — 해제 디렉토리를 다 지우지 못했습니다(기동 시 다시 지웁니다)", work);
            }
            if (wasInterrupted) Thread.currentThread().interrupt();
            jobs.remove(filename, p);
        }
    }

    private void applySummary(SosReportAnalysisEntity e, SosReportResult r) {
        clearSummary(e);
        SosReportResult.Overview o = r.getOverview();
        e.setHostname(trunc(o.getHostname(), 255));
        e.setOsRelease(trunc(o.getOsRelease(), 200));
        e.setKernel(trunc(o.getKernel(), 200));
        e.setCollectedAt(parseDate(o.getCollectedAt()));
        e.setSeverity(r.getKpi().getSeverity());
        e.setFindingCount(r.getKpi().getFindingCount());
        e.setEntryCount(r.getMeta().getEntries());
        e.setExtractedBytes(r.getMeta().getExtractedBytes());
        e.setRuleset(r.getMeta().getRuleset());
    }

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("EEE MMM d HH:mm:ss yyyy", Locale.ENGLISH);

    /** {@code Sun Dec 20 22:03:17 KST 2026} → 시각(표시용, 시간대는 수집 서버 기준 그대로). 못 읽으면 null. */
    static LocalDateTime parseDate(String s) {
        if (s == null) return null;
        String[] p = s.trim().split("\\s+");
        if (p.length != 6) return null;
        try {
            return LocalDateTime.parse(p[0] + " " + p[1] + " " + p[2] + " " + p[3] + " " + p[5], DATE_FMT);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** 실패 기록 — 저장 자체가 실패해도 예외를 올리지 않는다(실행기 스레드가 죽고 원인 로그가 사라진다). */
    private void fail(String filename, String code, String message, JobProgress p, long t0, String who, Throwable cause) {
        if (p != null) p.phase = "error";
        long elapsed = System.currentTimeMillis() - t0;
        if (cause != null) logger.error("[SosReport] action=analyze-failed file={} code={} elapsed={}ms by={} — {}", filename, code, elapsed, who, message, cause);
        else logger.warn("[SosReport] action=analyze-failed file={} code={} elapsed={}ms by={} — {}", filename, code, elapsed, who, message);
        try {
            SosReportAnalysisEntity e = repository.findByFilename(filename).orElse(null);
            if (e == null) return;
            e.setStatus(SosReportAnalysisEntity.STATUS_ERROR);
            e.setErrorCode(code);
            e.setErrorMessage(code + ": " + message);
            e.setAnalysisTimeMs(elapsed);
            e.setAnalyzedAt(LocalDateTime.now());
            repository.save(e);
        } catch (RuntimeException saveEx) {
            logger.error("[SosReport] action=analyze-failed-save-error file={} code={} — 실패 상태를 저장하지 못했습니다", filename, code, saveEx);
        }
    }

    /** 분석 취소. 실행 중이면 인터럽트로 멈추고, 아직 대기 중이면 여기서 직접 ERROR(CANCELLED) 를 쓴다. */
    public boolean cancel(String safeFilename, String who) {
        JobProgress p = jobs.get(safeFilename);
        if (p == null || p.future == null || p.future.isDone()) return false;
        boolean queued = "queued".equals(p.phase);
        boolean cancelled = p.future.cancel(true);
        if (cancelled && queued) {
            jobs.remove(safeFilename, p);
            fail(safeFilename, "CANCELLED", "분석이 취소되었습니다.", p, p.startedAt, who, null);
        }
        logger.info("[SosReport] action=cancel file={} queued={} cancelled={} by={}", safeFilename, queued, cancelled, who);
        return cancelled;
    }

    /** 기동 직후 — 끊긴 분석을 ERROR(INTERRUPTED) 로 돌리고 남은 해제 디렉토리를 지운다. */
    @EventListener(ApplicationReadyEvent.class)
    public void recoverInterrupted() {
        cleanTmp();
        try {
            for (SosReportAnalysisEntity e : repository.findByStatus(SosReportAnalysisEntity.STATUS_ANALYZING)) {
                if (isAnalyzing(e.getFilename())) continue;
                markInterrupted(e, "startup");
            }
        } catch (RuntimeException ex) {
            logger.warn("[SosReport] action=recover-failed — {}", ex.toString());
        }
    }

    /** {@code tmp/} 에 남은 해제 디렉토리({@code sos-*})와 받다 만 업로드({@code *.part})를 지운다. 돌고 있는 분석이 있으면 건드리지 않는다. */
    void cleanTmp() {
        if (!jobs.isEmpty()) return;
        File[] left = tmpDir().listFiles();
        if (left == null) return;
        int n = 0;
        for (File f : left) {
            boolean ours = (f.isDirectory() && f.getName().startsWith("sos-")) || (f.isFile() && f.getName().endsWith(".part"));
            if (!ours) continue;
            if (SafeArchive.deleteTree(f)) n++;
            else logger.warn("[SosReport] action=tmp-clean-failed path={}", f);
        }
        if (n > 0) logger.info("[SosReport] action=tmp-clean removed={} by=system", n);
    }

    private void markInterrupted(SosReportAnalysisEntity e, String where) {
        e.setStatus(SosReportAnalysisEntity.STATUS_ERROR);
        e.setErrorCode("INTERRUPTED");
        e.setErrorMessage("INTERRUPTED: 분석이 끝나기 전에 서버가 재시작되어 중단되었습니다. 다시 분석하세요.");
        repository.save(e);
        logger.warn("[SosReport] action=recover-interrupted file={} at={} by=system", e.getFilename(), where);
    }

    /** 진행 상태 맵 — 폴링 응답. */
    public Map<String, Object> getStatus(String safeFilename) {
        Map<String, Object> m = new LinkedHashMap<>();
        Optional<SosReportAnalysisEntity> oe = repository.findByFilename(safeFilename);
        if (oe.isPresent() && SosReportAnalysisEntity.STATUS_ANALYZING.equals(oe.get().getStatus()) && !isAnalyzing(safeFilename)) {
            // 제출 도중(상태 저장 ↔ 작업 등록 사이)을 고아로 오인하지 않게 제출과 같은 락에서 다시 본다
            synchronized (this) {
                oe = repository.findByFilename(safeFilename);
                if (oe.isPresent() && SosReportAnalysisEntity.STATUS_ANALYZING.equals(oe.get().getStatus()) && !isAnalyzing(safeFilename)) {
                    markInterrupted(oe.get(), "status");
                }
            }
        }
        String status = oe.map(SosReportAnalysisEntity::getStatus)
                .orElse(fileOf(safeFilename).isFile() ? SosReportAnalysisEntity.STATUS_NOT_ANALYZED : "MISSING");
        m.put("status", status);
        JobProgress p = jobs.get(safeFilename);
        if (p != null) {
            m.put("phase", p.phase);
            m.put("bytes", p.bytes);
            m.put("entries", p.entries);
            m.put("totalBytes", p.totalBytes);
            m.put("elapsedMs", System.currentTimeMillis() - p.startedAt);
        }
        oe.ifPresent(x -> {
            if (x.getErrorMessage() != null) m.put("error", x.getErrorMessage());
            if (x.getErrorCode() != null) m.put("errorCode", x.getErrorCode());
        });
        return m;
    }

    // ── 결과 조회 ────────────────────────────────────────────────

    public Optional<String> loadResultJson(String safeFilename) {
        return detailRepository.findByFilename(safeFilename).map(SosReportResultDetailEntity::getResultJson)
                .filter(s -> s != null && !s.isBlank());
    }

    public Optional<String> loadIndexJson(String safeFilename) {
        return detailRepository.findByFilename(safeFilename).map(SosReportResultDetailEntity::getEntryIndexJson)
                .filter(s -> s != null && !s.isBlank());
    }

    public Optional<SosReportResult> loadResult(String safeFilename) {
        SosReportResult cached = resultCache.get(safeFilename);
        if (cached != null) return Optional.of(cached);
        Optional<String> json = loadResultJson(safeFilename);
        if (json.isEmpty()) return Optional.empty();
        SosReportResult r = SosResultCodec.fromJson(json.get());
        if (r == null) {
            logger.warn("[SosReport] action=result-corrupt file={} — result_json 을 읽을 수 없습니다", safeFilename);
            return Optional.empty();
        }
        resultCache.put(safeFilename, r);
        return Optional.of(r);
    }

    private Map<String, SafeArchive.Entry> indexOf(String safeFilename) {
        Map<String, SafeArchive.Entry> m = indexCache.get(safeFilename);
        if (m != null) return m;
        Map<String, SafeArchive.Entry> built = new HashMap<>();
        for (SafeArchive.Entry e : SosResultCodec.indexFromJson(loadIndexJson(safeFilename).orElse(null))) built.put(e.path(), e);
        indexCache.put(safeFilename, built);
        return built;
    }

    // ── 삭제 ────────────────────────────────────────────────────

    public void delete(String safeFilename, boolean deleteFile, String who) {
        JobProgress p = jobs.remove(safeFilename);
        if (p != null && p.future != null) p.future.cancel(true);
        // 원본부터 지운다 — 못 지우면 기록·결과를 그대로 두고 던진다(보안 조치 S6-005, 함정 151)
        if (deleteFile) {
            com.heapdump.analyzer.util.FileDeletes del = new com.heapdump.analyzer.util.FileDeletes(logger, "SosReport");
            File f = fileOf(safeFilename);
            if (f.isFile()) del.file(f);
            del.requireAllDeleted("분석 결과와 기록은 그대로 두었습니다.");
        }
        resultCache.remove(safeFilename);
        indexCache.remove(safeFilename);
        detailRepository.deleteByFilename(safeFilename);
        aiInsight.deleteAiInsight(insightKey(safeFilename));
        Optional<SosReportAnalysisEntity> e = repository.findByFilename(safeFilename);
        if (deleteFile) {
            e.ifPresent(repository::delete);
        } else {
            e.ifPresent(x -> {
                clearSummary(x);
                x.setErrorCode(null);
                x.setErrorMessage(null);
                x.setStatus(SosReportAnalysisEntity.STATUS_NOT_ANALYZED);
                repository.save(x);
            });
        }
        logger.info("[SosReport] action=delete file={} deleteFile={} by={}", safeFilename, deleteFile, who);
    }

    // ── 원문 열람 ────────────────────────────────────────────────

    /**
     * 아카이브 안의 파일 한 조각. 경로는 저장된 색인의 일반 파일이어야 한다(심볼릭 링크면 대상으로 건너간다).
     * @return {@code path}(실제로 읽은 경로)·{@code size}·{@code offset}·{@code next}(다음 조각 시작, 끝이면 -1)·{@code text} 또는 {@code binary:true}
     */
    public Map<String, Object> readFile(String safeFilename, String path, long offset) throws IOException {
        File archive = fileOf(safeFilename);
        if (!archive.isFile()) throw new SosException("FILE_MISSING", "원본 파일이 없습니다: " + safeFilename);
        Map<String, SafeArchive.Entry> index = indexOf(safeFilename);
        if (index.isEmpty()) throw new SosException("NO_RESULT", "분석 결과가 없습니다. 먼저 분석하세요.");
        SafeArchive.Entry e = path == null ? null : index.get(path);
        for (int hop = 0; e != null && e.type() == SafeArchive.TYPE_LINK && hop < 8; hop++) {
            String to = SafeArchive.resolveLink(e.path(), e.link());
            e = to == null ? null : index.get(to);
        }
        if (e == null || e.type() != SafeArchive.TYPE_FILE) throw new IllegalArgumentException("이 sosreport 에 없는 파일입니다.");
        long off = Math.max(0, offset);
        int chunk = Math.max(4096, Math.min(config.getSosReportViewChunkBytes(), 4 * 1024 * 1024));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("path", e.path());
        out.put("size", e.size());
        out.put("offset", off);
        if (off >= e.size()) {
            out.put("text", "");
            out.put("next", -1);
            return out;
        }
        if (!scanSlots.tryAcquire()) throw new BusyException("다른 원문 요청을 처리하고 있습니다. 잠시 후 다시 시도하세요.");
        byte[] data;
        try {
            data = SafeArchive.readEntry(archive, config.getSosReportXzMemoryKb(), e.path(), off, chunk);
        } finally {
            scanSlots.release();
        }
        if (data == null) throw new SosException("ENTRY_MISSING", "아카이브에서 파일을 찾지 못했습니다(원본이 바뀌었을 수 있습니다). 다시 분석하세요.");
        if (isBinary(data)) {
            out.put("binary", true);
            out.put("next", -1);
            return out;
        }
        boolean more = off + data.length < e.size();
        int len = data.length;
        if (more) {
            // 조각 끝이 줄 중간·멀티바이트 문자 중간이면 마지막 줄바꿈까지만 내린다
            int nl = len - 1;
            while (nl > 0 && data[nl] != '\n') nl--;
            if (nl > 0) len = nl + 1;
        }
        out.put("text", new String(data, 0, len, StandardCharsets.UTF_8));
        out.put("next", more ? off + len : -1);
        return out;
    }

    static boolean isBinary(byte[] data) {
        int n = Math.min(data.length, 8192);
        for (int i = 0; i < n; i++) if (data[i] == 0) return true;
        return false;
    }

    // ── 찾기 ────────────────────────────────────────────────────

    /**
     * 아카이브 전체에서 문자열을 찾는다(대소문자 무시, 정규식 아님). 한 번에 한 건만 돈다.
     * @param scope {@code logs}(var/log·sos_commands/logs·dmesg) 또는 {@code all}
     */
    public Map<String, Object> search(String safeFilename, String query, String scope) throws IOException {
        File archive = fileOf(safeFilename);
        if (!archive.isFile()) throw new SosException("FILE_MISSING", "원본 파일이 없습니다: " + safeFilename);
        String q = query == null ? "" : query.trim();
        if (q.length() < SEARCH_QUERY_MIN || q.length() > SEARCH_QUERY_MAX) {
            throw new IllegalArgumentException("찾을 말은 " + SEARCH_QUERY_MIN + "~" + SEARCH_QUERY_MAX + "자로 입력하세요.");
        }
        boolean all = "all".equals(scope);
        String needle = q.toLowerCase(Locale.ROOT);
        int maxHits = Math.max(10, config.getSosReportSearchMaxHits());
        long deadline = System.currentTimeMillis() + Math.max(5, config.getSosReportSearchTimeoutSeconds()) * 1000L;
        if (!searchSlot.tryAcquire()) throw new BusyException("다른 찾기가 진행 중입니다. 끝난 뒤 다시 시도하세요.");
        List<Map<String, Object>> hits = new ArrayList<>();
        boolean[] flags = new boolean[2];   // [0] 건수 상한, [1] 시간 초과
        int[] files = {0};
        long t0 = System.currentTimeMillis();
        try {
            SafeArchive.scan(archive, config.getSosReportXzMemoryKb(), (e, in) -> {
                if (System.currentTimeMillis() > deadline) { flags[1] = true; return false; }
                if (e.type() != SafeArchive.TYPE_FILE || e.size() == 0 || !inScope(e.path(), all)) return true;
                BufferedInputStream bin = new BufferedInputStream(new NoClose(in), 1 << 16);
                bin.mark(8192);
                byte[] head = bin.readNBytes(4096);
                bin.reset();
                if (isBinary(head)) return true;
                files[0]++;
                // 닫지 않는다 — 닫으면 tar 스트림이 닫힌다(NoClose 가 막지만 리더도 열어 둔다)
                SosLineReader lr = new SosLineReader(new Capped(bin, SEARCH_FILE_MAX), SosLogScanner.MAX_LINE);
                String l;
                int no = 0;
                while ((l = lr.readLine()) != null) {
                    no++;
                    if ((no & 0xfff) == 0 && System.currentTimeMillis() > deadline) { flags[1] = true; return false; }
                    if (!containsIgnoreCase(l, needle)) continue;
                    Map<String, Object> h = new LinkedHashMap<>();
                    h.put("path", e.path());
                    h.put("line", no);
                    h.put("text", l.length() > 400 ? l.substring(0, 400) + "…" : l);
                    hits.add(h);
                    if (hits.size() >= maxHits) { flags[0] = true; return false; }
                }
                return true;
            });
        } finally {
            searchSlot.release();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("query", q);
        out.put("scope", all ? "all" : "logs");
        out.put("hits", hits);
        out.put("files", files[0]);
        out.put("truncated", flags[0]);
        out.put("timedOut", flags[1]);
        out.put("elapsedMs", System.currentTimeMillis() - t0);
        return out;
    }

    static boolean inScope(String path, boolean all) {
        if (path.startsWith("sys/") || path.equals("proc/kallsyms") || path.startsWith("sos_reports/")) return false;   // 양만 많고 찾을 것이 없다
        if (all) return true;
        return path.startsWith("var/log/") || path.startsWith("sos_commands/logs/") || path.startsWith("sos_commands/kernel/dmesg")
                || path.equals("sos_logs/sos.log");
    }

    static boolean containsIgnoreCase(String line, String lowerNeedle) {
        int n = lowerNeedle.length(), max = line.length() - n;
        for (int i = 0; i <= max; i++) {
            if (line.regionMatches(true, i, lowerNeedle, 0, n)) return true;
        }
        return false;
    }

    /** tar 스트림을 닫지 않게 감싼다. */
    private static final class NoClose extends FilterInputStream {
        NoClose(InputStream in) { super(in); }
        @Override public void close() { /* tar 스트림은 scan 이 닫는다 */ }
    }

    /** 읽는 양에 상한을 둔다. */
    private static final class Capped extends FilterInputStream {
        private long left;
        Capped(InputStream in, long max) { super(in); this.left = max; }
        @Override public int read() throws IOException {
            if (left <= 0) return -1;
            int b = super.read();
            if (b >= 0) left--;
            return b;
        }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (left <= 0) return -1;
            int n = super.read(b, off, (int) Math.min(len, left));
            if (n > 0) left -= n;
            return n;
        }
        @Override public void close() { /* 바깥 스트림은 scan 이 닫는다 */ }
    }

    // ── AI ──────────────────────────────────────────────────────

    public boolean isLlmEnabled() { return llmConfig.isLlmEnabled(); }
    public void saveAiInsight(String key, Map<String, Object> data) { aiInsight.saveAiInsight(key, data); }
    public Map<String, Object> loadAiInsight(String key) { return aiInsight.loadAiInsight(key); }
    public boolean deleteAiInsight(String key) { return aiInsight.deleteAiInsight(key); }

    /**
     * AI 분석 — 규칙 결과만 프롬프트로 보낸다. 호스트명·IP·MAC·계정은 별칭으로 바꿔 보내고 응답에서 되돌린다({@link SosAliasMap}).
     * 호출량 게이트·Prompt Security·출력 가림은 {@code LlmConfigService.callLlmAnalysis} 가 한다.
     */
    public Map<String, Object> analyzeWithAi(String safeFilename) {
        Optional<SosReportResult> r = loadResult(safeFilename);
        if (r.isEmpty()) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("success", false);
            err.put("errorCode", "NO_RESULT");
            err.put("error", "분석 결과가 없습니다. sosreport 를 먼저 분석하세요.");
            return err;
        }
        SosAliasMap alias = SosAliasMap.from(r.get());
        String prompt = SosReportPromptBuilder.build(r.get(), alias);
        Map<String, Object> res = llmConfig.callLlmAnalysis(prompt, SosReportPromptBuilder.SYSTEM_PROMPT);
        if (res != null && Boolean.TRUE.equals(res.get("success")) && res.get("data") instanceof Map) {
            @SuppressWarnings("unchecked") Map<String, Object> data = (Map<String, Object>) res.get("data");
            Map<String, Object> norm = new LinkedHashMap<>(GcAiResponseNormalizer.normalize(data));
            @SuppressWarnings("unchecked") Map<String, Object> back = (Map<String, Object>) alias.unmaskDeep(norm);
            res.put("data", back);
        }
        return res;
    }

    private static String trunc(String s, int n) { return s == null || s.length() <= n ? s : s.substring(0, n); }
}
