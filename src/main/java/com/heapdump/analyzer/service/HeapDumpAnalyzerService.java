package com.heapdump.analyzer.service;

import com.heapdump.analyzer.util.PublicErrors;
import tools.jackson.databind.ObjectMapper;
import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.model.*;
import com.heapdump.analyzer.model.entity.AiInsightEntity;
import com.heapdump.analyzer.model.entity.AnalysisHistoryEntity;
import com.heapdump.analyzer.model.entity.AnalysisResultDetailEntity;
import com.heapdump.analyzer.model.entity.DominatorRefsEntity;
import com.heapdump.analyzer.parser.MatReportParser;
import com.heapdump.analyzer.model.entity.DumpTransferLog;
import com.heapdump.analyzer.model.entity.TargetServer;
import com.heapdump.analyzer.repository.AiChatMessageRepository;
import com.heapdump.analyzer.repository.AiChatSessionRepository;
import com.heapdump.analyzer.repository.AiInsightRepository;
import com.heapdump.analyzer.repository.AnalysisHistoryRepository;
import com.heapdump.analyzer.repository.AnalysisResultDetailRepository;
import com.heapdump.analyzer.repository.DominatorRefsRepository;
import com.heapdump.analyzer.repository.DumpTransferLogRepository;
import com.heapdump.analyzer.repository.TargetServerRepository;
import com.heapdump.analyzer.util.MatErrorHint;
import com.heapdump.analyzer.util.FileDeletes;
import com.heapdump.analyzer.util.FormatUtils;
import com.heapdump.analyzer.util.WasInstanceName;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.servlet.autoconfigure.MultipartProperties;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.*;
import java.nio.file.*;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Heap Dump 분석 서비스 (MAT CLI + SSE + 디스크 영속화)
 *
 * 신규 기능:
 *   - setKeepUnreachableObjects(): 런타임 설정 변경
 *   - isKeepUnreachableObjects():  현재 설정 조회
 *   - getCachedResultCount():       캐시된 결과 수
 *   - getHeapDumpDirectory():       디렉토리 경로
 *   - getMatCliPath():              MAT CLI 경로
 */
@Service
public class HeapDumpAnalyzerService {

    private static final Logger logger = LoggerFactory.getLogger(HeapDumpAnalyzerService.class);
    // MAT_TIMEOUT_MINUTES → config.getMatTimeoutMinutes()로 이동
    private static final String RESULT_JSON      = "result.json";
    private static final String DOM_REFS_FILE    = "dominator-refs.json";
    // AI_INSIGHT_FILE 상수는 AiInsightManager 내부로 이동 (Phase 7-5)
    private static final String MAT_LOG_FILE     = "mat.log";
    private static final String TMP_DIR_NAME     = "tmp";

    private final HeapDumpConfig  config;
    private final MatReportParser parser;
    private final AnalysisHistoryRepository analysisHistoryRepository;
    private final AnalysisResultDetailRepository resultDetailRepository;
    private final DominatorRefsRepository dominatorRefsRepository;
    private final AiInsightRepository aiInsightRepository;
    private final AiChatSessionRepository aiChatSessionRepository;
    private final AiChatMessageRepository aiChatMessageRepository;
    private final DumpTransferLogRepository transferLogRepository;
    private final TargetServerRepository targetServerRepository;
    /** JVM 힙 설정 확정(전송 캡처 → analysis_history). 필드 주입 — 생성자 인자 15개에 더 얹지 않는다. null 가드 있음. */
    @org.springframework.beans.factory.annotation.Autowired
    private JvmHeapInfoService jvmHeapInfoService;
    private final HeapAnalysisResultCache resultCache;
    private final FileManagementService fileMgmt;
    private final LlmConfigService llmConfig;
    private final LlmRateLimitService llmRateLimitService;
    private final RagConfigService ragConfig;
    private final TwoFactorConfigService twoFactorConfig;
    private final PasswordPolicyConfigService passwordPolicyConfig;
    private final AccountLockPolicyConfigService accountLockPolicyConfig;
    private final ClientIpConfigService clientIpConfig;
    private final ConcurrentLoginConfigService concurrentLoginConfig;
    /** AI 입·출력 민감정보 탐지 토글 3종 — 영속화만 여기서 트리거(함정 40). */
    private final com.heapdump.analyzer.service.llmguard.LlmGuardService llmGuard;
    /** 사내 Prompt Security 연동 설정(2026-12-21) — 함정 40 의 3-hook 대상. */
    private final com.heapdump.analyzer.service.promptsecurity.PromptSecurityService promptSecurity;
    private final RemoteDumpService remoteDumpService;
    private final AiInsightManager aiInsight;

    public MatReportParser getParser() { return parser; }
    private final ObjectMapper    objectMapper = new ObjectMapper();

    // 비동기 실행 스레드 풀 (application.properties에서 설정, @PostConstruct에서 초기화)
    private java.util.concurrent.ThreadPoolExecutor executor;

    // 분석 동시 실행 제한: 한 번에 1개만 실행, 나머지는 큐 대기
    private final java.util.concurrent.Semaphore analysisSemaphore = new java.util.concurrent.Semaphore(1);
    private final java.util.concurrent.atomic.AtomicInteger queueSize = new java.util.concurrent.atomic.AtomicInteger(0);
    private volatile String currentAnalysisFilename = null;

    // 활성 분석 태스크 추적 (명시적 취소 API용)
    private final ConcurrentHashMap<String, java.util.concurrent.Future<?>> activeTasks = new ConcurrentHashMap<>();

    // 활성 메인 분석 MAT 프로세스 추적 (취소 시 자식 프로세스 강제 종료용)
    private final ConcurrentHashMap<String, Process> activeMatProcesses = new ConcurrentHashMap<>();

    // 살아 있는 MAT 프로세스 전부(메인 분석 + 단독 쿼리) — 앱 종료 때 자식까지 정리한다(보안 조사 S4-006)
    private final java.util.Set<Process> liveMatProcesses = ConcurrentHashMap.newKeySet();

    /** MAT 가 끝난 뒤 출력 리더를 기다리는 상한. 끝난 MAT 는 곧 표준 출력을 닫으므로 이 시간은 고아가 파이프를 쥔 경우에만 쓰인다. */
    static final long MAT_READER_DRAIN_MS = 30_000L;

    // 클라이언트 disconnect 로 전송 불가가 된 SSE emitter 집합.
    // 여기 담긴 emitter 로는 sendProgress 가 전송을 건너뛰되(로그 스팸 방지) 분석은 백그라운드로 계속한다.
    private final java.util.Set<SseEmitter> deadEmitters =
            java.util.Collections.newSetFromMap(new ConcurrentHashMap<>());

    // Dominator Refs 사전계산 전용 직렬 executor (분석 풀과 분리, 글로벌 동시 1개)
    private final ExecutorService domRefPrecomputeExecutor =
            Executors.newSingleThreadExecutor(r -> {
                Thread th = new Thread(r, "dom-ref-precompute");
                th.setDaemon(true);
                return th;
            });
    // 사전계산 refs(analysis_dominator_refs) 파싱 결과 캐시: filename → (address → {incoming,outgoing})
    private final ConcurrentHashMap<String, Map<String, Map<String, List<com.heapdump.analyzer.model.DominatorRefEntry>>>> domRefSidecarCache
            = new ConcurrentHashMap<>();

    // ── MAT 프로세스 동시성 게이트 (메모리 기반 동적) ────────────────────────────
    // MAT 자식 프로세스(MemoryAnalyzer)는 각 -Xmx(MemoryAnalyzer.ini) 만큼 힙을 점유한다.
    // 호스트 RAM / 앱 -Xmx / MAT -Xmx 로 동시 실행 가능 개수를 산정해 모든 MAT spawn(분석·precompute·lazy)
    // 을 게이트한다. 저용량(예: 4GB)=1 → 직렬화(양보). 고용량(예: 32GB)=N → 동시 실행 허용.
    // MAT -Xmx 를 설정 UI 로 바꾸면 setMatHeapSize → recompute 로 즉시 재산정(재기동 불필요).
    private final ResizableSemaphore matSlots = new ResizableSemaphore(1);
    private volatile int matMaxConcurrent = 1;

    /** 공정(FIFO) + 런타임 permit 변경 가능한 Semaphore. */
    static final class ResizableSemaphore extends java.util.concurrent.Semaphore {
        private int maxPermits;
        ResizableSemaphore(int permits) { super(Math.max(1, permits), true); this.maxPermits = Math.max(1, permits); }
        synchronized void setMaxPermits(int newMax) {
            if (newMax < 1) newMax = 1;
            int delta = newMax - maxPermits;
            if (delta > 0) release(delta);
            else if (delta < 0) reducePermits(-delta);
            maxPermits = newMax;
        }
        int getMaxPermits() { return maxPermits; }
    }

    // ── Observer 모드: 진행 상황 스냅샷 캐시 (파일명 → 최신 AnalysisProgress) ──
    private final ConcurrentHashMap<String, AnalysisProgress> lastProgressCache = new ConcurrentHashMap<>();
    // ── 재진입 경과시간 이어보기: 파일별 실제 분석 시작 시각(epoch millis) ──
    // 첫 RUNNING/PARSING 진행 전송 시 1회 기록, COMPLETED/ERROR 시 제거. 재실행 시 새 시작 시각 재기록.
    private final ConcurrentHashMap<String, Long> analysisStartEpoch = new ConcurrentHashMap<>();
    // ── Observer 모드: MAT 로그 캐시 (파일명 → 최근 500줄, ConcurrentLinkedDeque는 스레드 안전) ──
    private final ConcurrentHashMap<String, java.util.concurrent.ConcurrentLinkedDeque<String>> logCache
            = new ConcurrentHashMap<>();
    private static final int LOG_CACHE_MAX = 500;

    // 런타임 설정 (application.properties 초기값 → settings.json으로 영속화)
    private static final String SETTINGS_FILE = "settings.json";
    private final Object settingsLock = new Object();
    private volatile boolean keepUnreachableObjects;
    private volatile boolean compressAfterAnalysis;
    private volatile boolean dominatorRefsEnabled;

    // 업로드 최대 파일 크기 (bytes). 기본 5 GB. 최대 50 GB.
    public  static final long MAX_UPLOAD_LIMIT_BYTES = 50L * 1024 * 1024 * 1024;
    private static final long DEFAULT_UPLOAD_SIZE_BYTES = 5L * 1024 * 1024 * 1024;
    private volatile long maxUploadSizeBytes = DEFAULT_UPLOAD_SIZE_BYTES;

    // 확장자 화이트리스트(.hprof/.bin/.dump + .gz) 우회 — 기본 false (검증 유지)
    private volatile boolean allowAllExtensions = false;

    // 세션 무동작 만료 (분 단위 — 10·20·30·60~360분, 기본 30분). 보안 조치 S2-006(2026-12-19)으로 시간 단위에서 바꿨다.
    // 허용값·옛 settings.json(sessionTimeoutHours) 이어받기는 SessionTimeoutPolicy.
    private volatile int sessionTimeoutMinutes = com.heapdump.analyzer.config.SessionTimeoutPolicy.DEFAULT_MINUTES;

    // 대시보드 Detections 표시 기간 (일 단위). 기본 14일
    private volatile int dashboardDetectDays = 14;

    // LLM 런타임 설정은 LlmConfigService 로 이동 (Phase 7-2)
    // RAG 런타임 설정은 RagConfigService 로 이동 (Phase 7-3)
    // DEFAULT_CHAT_SYSTEM_PROMPT 는 LlmConfigService 내부 상수 (Phase 7-2)

    public HeapDumpAnalyzerService(HeapDumpConfig config, MatReportParser parser,
                                   AnalysisHistoryRepository analysisHistoryRepository,
                                   AnalysisResultDetailRepository resultDetailRepository,
                                   DominatorRefsRepository dominatorRefsRepository,
                                   AiInsightRepository aiInsightRepository,
                                   AiChatSessionRepository aiChatSessionRepository,
                                   AiChatMessageRepository aiChatMessageRepository,
                                   DumpTransferLogRepository transferLogRepository,
                                   TargetServerRepository targetServerRepository,
                                   HeapAnalysisResultCache resultCache,
                                   FileManagementService fileMgmt,
                                   LlmConfigService llmConfig,
                                   LlmRateLimitService llmRateLimitService,
                                   RagConfigService ragConfig,
                                   TwoFactorConfigService twoFactorConfig,
                                   PasswordPolicyConfigService passwordPolicyConfig,
                                   AccountLockPolicyConfigService accountLockPolicyConfig,
                                   ClientIpConfigService clientIpConfig,
                                   ConcurrentLoginConfigService concurrentLoginConfig,
                                   com.heapdump.analyzer.service.llmguard.LlmGuardService llmGuard,
                                   com.heapdump.analyzer.service.promptsecurity.PromptSecurityService promptSecurity,
                                   RemoteDumpService remoteDumpService,
                                   AiInsightManager aiInsight,
                                   MultipartProperties multipartProperties) {
        this.config  = config;
        this.parser  = parser;
        this.analysisHistoryRepository = analysisHistoryRepository;
        this.resultDetailRepository = resultDetailRepository;
        this.dominatorRefsRepository = dominatorRefsRepository;
        this.aiInsightRepository = aiInsightRepository;
        this.aiChatSessionRepository = aiChatSessionRepository;
        this.aiChatMessageRepository = aiChatMessageRepository;
        this.transferLogRepository = transferLogRepository;
        this.targetServerRepository = targetServerRepository;
        this.resultCache = resultCache;
        this.fileMgmt = fileMgmt;
        this.llmConfig = llmConfig;
        this.llmRateLimitService = llmRateLimitService;
        this.ragConfig = ragConfig;
        this.twoFactorConfig = twoFactorConfig;
        this.passwordPolicyConfig = passwordPolicyConfig;
        this.accountLockPolicyConfig = accountLockPolicyConfig;
        this.clientIpConfig = clientIpConfig;
        this.concurrentLoginConfig = concurrentLoginConfig;
        this.llmGuard = llmGuard;
        this.promptSecurity = promptSecurity;
        this.remoteDumpService = remoteDumpService;
        this.aiInsight = aiInsight;
        this.keepUnreachableObjects = config.isKeepUnreachableObjects();
        this.compressAfterAnalysis = config.isCompressAfterAnalysis();
        this.dominatorRefsEnabled = config.isDominatorRefsEnabled();
        // application.properties 의 spring.servlet.multipart.max-file-size 초기값 채택
        // (settings.json 로 덮어쓸 수 있음)
        try {
            if (multipartProperties != null && multipartProperties.getMaxFileSize() != null) {
                long initBytes = multipartProperties.getMaxFileSize().toBytes();
                if (initBytes > 0 && initBytes <= MAX_UPLOAD_LIMIT_BYTES) {
                    this.maxUploadSizeBytes = initBytes;
                }
            }
        } catch (Exception e) {
            logger.debug("[Config] multipart 최대 크기 조회 실패 — 기본 업로드 한도 유지: {}", e.toString());
        }
        // LLM/RAG 초기화는 각각 LlmConfigService/RagConfigService @PostConstruct 에서 수행
    }

    // ── 스레드 풀 초기화 ───────────────────────────────────────────

    private void initExecutor() {
        int core = config.getThreadPoolCoreSize();
        int max  = config.getThreadPoolMaxSize();
        int queue = config.getThreadPoolQueueCapacity();
        logger.info("[ThreadPool] 분석 스레드 풀 초기화: core={}, max={}, queue={}", core, max, queue);

        executor = new java.util.concurrent.ThreadPoolExecutor(
                core, max, 60L, TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>(queue),
                // 가득 차면 거부한다. 종전엔 요청 스레드(Tomcat)에서 직접 실행해, 분석 슬롯을 기다리는 동안 웹 스레드가 모두 묶였다(S7-001)
                new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
    }

    // ── 시작 시 디스크 결과 복원 ──────────────────────────────────

    @PostConstruct
    public void restoreResultsFromDisk() {
        // ── 스레드 풀 초기화 ──
        initExecutor();

        // 영속 설정 복원 (application.properties 기본값을 settings.json으로 덮어씀)
        loadPersistedSettings();

        // MAT 동시 실행 한도 산정 (호스트 RAM / 앱·MAT -Xmx 기반)
        recomputeMatConcurrency();

        File baseDir = new File(config.getHeapDumpDirectory());
        if (!baseDir.exists()) return;
        File dataDir = new File(config.getDataDirectory());

        // 기존 결과 디렉토리를 data/로 마이그레이션
        migrateOldResultDirs(baseDir, dataDir);

        // 구 스킴(확장자 제거 base) 결과 디렉토리 → 파일명 스킴으로 rename.
        // result.json 의 filename 필드가 근거이므로 반드시 DB 이관(=파일 삭제) **이전**에 실행.
        migrateResultDirsToFilenameScheme(dataDir);

        // 잔존 result.json → analysis_result_detail 이관 후 파일 삭제
        migrateResultJsonToDb(dataDir);

        // 잔존 dominator-refs.json → analysis_dominator_refs 이관 후 파일 삭제
        migrateDominatorRefsToDb(dataDir);

        // DB(analysis_result_detail)에서 결과 복원
        int loaded = restoreResultsFromDb();
        logger.info("Restored {} saved results from database (analysis_result_detail)", loaded);

        // 상위 디렉토리에 남은 .index/.threads 파일을 결과 디렉토리로 이동
        migrateStrayArtifacts(baseDir);

        // 기존 루트 디렉토리의 덤프 파일을 dumpfiles/로 마이그레이션
        migrateDumpFilesToNewDir();

        // 원본과 .gz가 동시에 존재하는 중복 파일 정리 (dumpfiles/ 디렉토리)
        File dumpDir = dumpFilesDirectory();
        File[] dumpDirFiles = dumpDir.listFiles((d, n) -> isValidHeapDumpFile(n));
        if (dumpDirFiles != null && dumpDirFiles.length > 0) {
            cleanupDuplicateGzFiles(dumpDirFiles);
        }

        // 이전 실행에서 남은 tmp 파일 정리
        cleanupTmpDir();

        // 기존 결과를 DB로 마이그레이션 (한 번만 실행)
        migrateExistingResultsToDb();

        // 저장된 Leak Suspects 를 _Leak_Suspects.zip 에서 재파싱 (파서/룰 수정분 소급 적용, 1회)
        migrateSuspectsReparse(dataDir);

        // dump_creation_time이 DB에 없는 기존 레코드를 캐시에서 백필
        backfillDumpCreationTimeToDb();

        // 기존 history 레코드 중 서버 정보가 누락된 항목 보정
        fixMissingServerInfoInHistory();
    }

    private void migrateExistingResultsToDb() {
        int migrated = 0;
        for (Map.Entry<String, HeapAnalysisResult> entry : resultCache.entries()) {
            String filename = entry.getKey();
            if (!analysisHistoryRepository.existsByFilename(filename)) {
                HeapAnalysisResult result = entry.getValue();
                saveAnalysisToDb(result);
                migrated++;
            }
        }
        if (migrated > 0) {
            logger.info("[DB Migration] {} existing results migrated to database", migrated);
        }
        // AI 인사이트 파일 → DB 마이그레이션
        migrateAiInsightsToDb();
    }

    /**
     * 저장된 Leak Suspects 재파싱 마이그레이션 (1회).
     *
     * <p>2026-08-06 이전 파서에는 세 가지 결함이 있었다:
     * ① MAT 파이 차트 이미지맵(&lt;map&gt;/&lt;area&gt;)이 suspect 로 오인돼 가짜 항목이 섞였고,
     * ② 등록 상한이 5 로 하드코딩돼 뒤쪽 진짜 suspect 가 잘려나갔으며,
     * ③ 룰 매칭이 클래스로더를 클래스명과 동등 취급해 WAS 룰이 정확한 라이브러리 룰을 가로챘다.
     * 이미 저장된 결과는 그 상태로 DB 에 남아 있다.
     *
     * <p>MAT 산출물 {@code _Leak_Suspects.zip} 이 결과 디렉토리에 그대로 있으므로
     * <b>힙 재분석(30~60초) 없이 ZIP 재파싱만으로</b> 소급 교정할 수 있다.
     * DB 원본을 로드해 leakSuspects 만 교체하고(나머지 필드 무변경) 다시 저장하며,
     * 인메모리 캐시에도 같은 목록을 반영한다.
     *
     * <p>중복 실행 방지는 data/ 의 마커 파일. suspects ZIP 이 없는 기록은 건너뛰고 원본을 유지하며,
     * 건별 실패는 warn 후 계속한다 — 한 건 때문에 기동이 막히지 않게 한다.
     */
    private static final String SUSPECTS_REPARSE_MARKER = ".suspects-reparse-v2";

    private void migrateSuspectsReparse(File dataDir) {
        if (dataDir == null) return;
        File marker = new File(dataDir, SUSPECTS_REPARSE_MARKER);
        if (marker.exists()) return;

        int updated = 0, skipped = 0, failed = 0;
        try {
            List<AnalysisResultDetailEntity> rows = resultDetailRepository.findAll();
            for (AnalysisResultDetailEntity row : rows) {
                String filename = row.getFilename();
                if (filename == null) { skipped++; continue; }
                try {
                    File resultDir = resultDirectory(filename);
                    if (!resultDir.exists()) { skipped++; continue; }

                    MatParseResult tmp = new MatParseResult();
                    parser.reparseSuspects(resultDir.getAbsolutePath(), stripExtension(filename), tmp);
                    List<LeakSuspect> fresh = tmp.getLeakSuspects();
                    if (fresh == null || fresh.isEmpty()) { skipped++; continue; }  // ZIP 없음/파싱 실패 → 원본 유지

                    HeapAnalysisResult stored = loadResultDetailFromDb(filename);
                    if (stored == null) { skipped++; continue; }
                    int before = stored.getLeakSuspects() == null ? 0 : stored.getLeakSuspects().size();
                    stored.setLeakSuspects(fresh);
                    saveResultDetailToDb(stored);

                    HeapAnalysisResult cached = resultCache.get(filename);
                    if (cached != null) cached.setLeakSuspects(fresh);

                    updated++;
                    if (before != fresh.size()) {
                        logger.info("[Suspects Reparse] {} — {}건 → {}건", filename, before, fresh.size());
                    }
                } catch (Exception ex) {
                    failed++;
                    logger.warn("[Suspects Reparse] {} 재파싱 실패: {}", filename,
                            ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
                }
            }
            logger.info("[Suspects Reparse] 완료 — 갱신 {}건 / 건너뜀 {}건 / 실패 {}건", updated, skipped, failed);
            // 마커 생성 실패는 무해 (다음 기동에 다시 수행 — 멱등)
            if (!marker.createNewFile()) {
                logger.debug("[Suspects Reparse] 마커 파일이 이미 존재: {}", marker.getAbsolutePath());
            }
        } catch (Exception e) {
            logger.warn("[Suspects Reparse] 마이그레이션 중 오류: {}", e.getMessage());
        }
    }

    private void backfillDumpCreationTimeToDb() {
        int filled = 0;
        try {
            List<AnalysisHistoryEntity> allHistory = analysisHistoryRepository.findAll();
            for (AnalysisHistoryEntity entity : allHistory) {
                if (entity.getDumpCreationTime() != null) continue;
                if (!"SUCCESS".equals(entity.getStatus())) continue;
                HeapAnalysisResult cached = resultCache.get(entity.getFilename());
                if (cached == null || cached.getDumpCreationTime() == null) continue;
                entity.setDumpCreationTime(cached.getDumpCreationTime());
                analysisHistoryRepository.save(entity);
                filled++;
            }
        } catch (Exception e) {
            logger.warn("[DB Backfill] dump_creation_time 백필 중 오류: {}", e.getMessage());
        }
        if (filled > 0) {
            logger.info("[DB Backfill] dump_creation_time {} 건 백필 완료", filled);
        }
    }

    private void fixMissingServerInfoInHistory() {
        try {
            List<AnalysisHistoryEntity> allHistory = analysisHistoryRepository.findAll();
            int fixed = 0;
            for (AnalysisHistoryEntity entity : allHistory) {
                if (entity.getServerName() != null && !entity.getServerName().isEmpty()) continue;
                // 전송 로그에서 서버 정보 조회
                List<DumpTransferLog> logs = transferLogRepository
                        .findByFilenameAndTransferStatusOrderByCompletedAtDesc(entity.getFilename(), "SUCCESS");
                if (!logs.isEmpty()) {
                    DumpTransferLog log = logs.get(0);
                    entity.setServerId(log.getServerId());
                    Optional<TargetServer> serverOpt = targetServerRepository.findById(log.getServerId());
                    if (serverOpt.isPresent()) {
                        entity.setServerName(serverOpt.get().getName());
                        analysisHistoryRepository.save(entity);
                        fixed++;
                    }
                }
            }
            if (fixed > 0) {
                logger.info("[DB Fix] Updated server info for {} history records from transfer logs", fixed);
            }
        } catch (Exception e) {
            logger.warn("[DB Fix] Failed to fix missing server info: {}", e.getMessage());
        }
    }

    /**
     * 로컬 저장 파일명으로 출처 서버명을 조회한다.
     * SSH 전송 로그(DumpTransferLog, SUCCESS)의 최신 항목 → serverId → TargetServer.name.
     * 전송 이력이 없으면(수동 업로드) null. analysis_history.server_name 이 아직 없는
     * 코어/실행파일/미분석 힙덤프의 Files 페이지 "서버" 칼럼 표시에 사용(전송 로그 기반, 소급 적용).
     */
    public String resolveServerNameByFilename(String filename) {
        if (filename == null || filename.isEmpty()) return null;
        try {
            List<DumpTransferLog> logs = transferLogRepository
                    .findByFilenameAndTransferStatusOrderByCompletedAtDesc(filename, "SUCCESS");
            if (logs.isEmpty()) return null;
            Long serverId = logs.get(0).getServerId();
            if (serverId == null) return null;
            return targetServerRepository.findById(serverId)
                    .map(com.heapdump.analyzer.model.entity.TargetServer::getName)
                    .orElse(null);
        } catch (Exception e) {
            logger.debug("[Server] resolveServerNameByFilename 실패 (무시): {} — {}", filename, e.getMessage());
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private void migrateAiInsightsToDb() {
        aiInsight.migrateAiInsightsToDb();
    }

    // ── 상세 결과 영속화 (analysis_result_detail) ────────────────

    /**
     * 분석 상세 결과를 DB(analysis_result_detail)에 저장한다.
     * matLog 는 제외(디스크 mat.log 유지) — cloneWithoutLog 가 이미 null 처리.
     */
    private void saveResultDetailToDb(HeapAnalysisResult slim) {
        if (slim == null || slim.getFilename() == null) return;
        try {
            String json = objectMapper.writeValueAsString(slim);
            AnalysisResultDetailEntity e = resultDetailRepository.findByFilename(slim.getFilename())
                    .orElseGet(AnalysisResultDetailEntity::new);
            e.setFilename(slim.getFilename());
            e.setResultJson(json);
            resultDetailRepository.save(e);
            logger.info("[DB] Result detail saved for {} ({} chars)", slim.getFilename(), json.length());
        } catch (Exception ex) {
            logger.warn("[DB] Failed to save result detail for {}: {}", slim.getFilename(),
                    ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
        }
    }

    /** DB 상세 결과 1건 로드 (역직렬화 실패 시 null). */
    private HeapAnalysisResult loadResultDetailFromDb(String filename) {
        try {
            return resultDetailRepository.findByFilename(filename)
                    .map(e -> {
                        try {
                            return objectMapper.readValue(e.getResultJson(), HeapAnalysisResult.class);
                        } catch (Exception ex) {
                            logger.warn("[DB] Failed to parse result detail for {}: {}", filename, ex.getMessage());
                            return null;
                        }
                    })
                    .orElse(null);
        } catch (Exception e) {
            logger.warn("[DB] Failed to load result detail for {}: {}", filename, e.getMessage());
            return null;
        }
    }

    private void deleteResultDetailFromDb(String filename) {
        try {
            resultDetailRepository.deleteByFilename(filename);
        } catch (Exception e) {
            logger.warn("[DB] Failed to delete result detail for {}: {}", filename, e.getMessage());
        }
    }

    /**
     * 기동 시 analysis_result_detail 전량을 resultCache 로 복원.
     * (구 디스크 스캔 loadResultFromDir 대체 — 디스크에는 ZIP/.index/.threads/mat.log 만 남는다.)
     */
    private int restoreResultsFromDb() {
        int loaded = 0;
        List<AnalysisResultDetailEntity> all;
        try {
            all = resultDetailRepository.findAll();
        } catch (Exception e) {
            logger.error("[DB] Failed to load analysis_result_detail — 결과 복원 생략: {}", e.getMessage());
            return 0;
        }
        for (AnalysisResultDetailEntity entity : all) {
            try {
                HeapAnalysisResult r = objectMapper.readValue(entity.getResultJson(), HeapAnalysisResult.class);
                if (r == null || r.getFilename() == null) continue;
                if (r.getAnalysisStatus() != HeapAnalysisResult.AnalysisStatus.SUCCESS
                        && r.getAnalysisStatus() != HeapAnalysisResult.AnalysisStatus.ERROR) continue;
                attachMatLog(r);
                // Heap 데이터 없는 SUCCESS → ERROR로 보정 (보정본을 DB 에 반영)
                if (r.getAnalysisStatus() == HeapAnalysisResult.AnalysisStatus.SUCCESS
                        && r.getTotalHeapSize() <= 0 && r.getUsedHeapSize() <= 0) {
                    r.setAnalysisStatus(HeapAnalysisResult.AnalysisStatus.ERROR);
                    if (r.getErrorMessage() == null || r.getErrorMessage().isEmpty()) {
                        r.setErrorMessage("Heap data not available — MAT ZIP 파싱 결과에 힙 데이터가 없습니다.");
                    }
                    logger.info("Corrected status to ERROR for {} (no heap data)", r.getFilename());
                    saveResultDetailToDb(cloneWithoutLog(r));
                }
                // 기존 캐시의 MAT HTML 재정제 (body 추출 등)
                if (r.getAnalysisStatus() == HeapAnalysisResult.AnalysisStatus.SUCCESS) {
                    sanitizeCachedHtml(r);
                }
                resultCache.put(r.getFilename(), r);
                loaded++;
            } catch (Exception e) {
                logger.warn("Failed to restore result detail for {}: {}", entity.getFilename(), e.getMessage());
            }
        }
        return loaded;
    }

    /** 결과 디렉토리의 mat.log 를 결과 객체에 부착 (DB 에는 저장하지 않는 항목). */
    private void attachMatLog(HeapAnalysisResult r) {
        File logFile = new File(resultDirectory(r.getFilename()), MAT_LOG_FILE);
        if (!logFile.exists()) return;
        try {
            r.setMatLog(new String(Files.readAllBytes(logFile.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException e) {
            logger.debug("Failed to read mat.log for {}: {}", r.getFilename(), e.getMessage());
        }
    }

    /**
     * 구 스킴(확장자 제거 base) 결과 디렉토리를 파일명 스킴으로 rename.
     *
     * 판단 근거는 디렉토리 안의 result.json `filename` 필드뿐이므로 {@link #migrateResultJsonToDb}
     * 보다 **먼저** 실행되어야 한다. result.json 이 없는 디렉토리는 손대지 않는다(이관 완료분 포함).
     */
    private void migrateResultDirsToFilenameScheme(File dataDir) {
        if (!dataDir.exists()) return;
        File[] subDirs = dataDir.listFiles(File::isDirectory);
        if (subDirs == null) return;
        int renamed = 0;
        for (File dir : subDirs) {
            File resultFile = new File(dir, RESULT_JSON);
            if (!resultFile.exists()) continue;
            String filename;
            try {
                HeapAnalysisResult r = objectMapper.readValue(resultFile, HeapAnalysisResult.class);
                filename = (r != null) ? r.getFilename() : null;
            } catch (Exception e) {
                logger.warn("[Migrate-DirScheme] result.json 파싱 실패 — 건너뜀: {} ({})",
                        dir.getName(), e.getMessage());
                continue;
            }
            if (filename == null || filename.isEmpty()) continue;
            filename = new File(filename).getName();
            if (dir.getName().equals(filename)) continue;   // 이미 파일명 스킴

            File target = new File(dataDir, filename);
            if (target.exists()) {
                logger.warn("[Migrate-DirScheme] 대상 디렉토리가 이미 존재 — 건너뜀: {} → {}",
                        dir.getName(), filename);
                continue;
            }
            try {
                Files.move(dir.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
                renamed++;
                logger.info("[Migrate-DirScheme] {} → {}", dir.getName(), filename);
            } catch (IOException e) {
                logger.warn("[Migrate-DirScheme] rename 실패: {} → {} ({})",
                        dir.getName(), filename, e.getMessage());
            }
        }
        if (renamed > 0) {
            logger.info("[Migrate-DirScheme] 결과 디렉토리 {} 건을 파일명 스킴으로 전환", renamed);
        }
    }

    /**
     * 잔존 result.json → analysis_result_detail 이관 후 파일 삭제.
     *
     * ai_insight.json 과 동일 정책: **DB 저장이 확인된 경우에만** 파일을 지운다(실패 시 다음 기동 재시도).
     * dumpCreationTime 이 비어 있으면(구 cloneWithoutLog 누락분) Overview ZIP 에서 1회 백필해
     * 매 기동 재파싱이 반복되지 않게 한다.
     */
    private void migrateResultJsonToDb(File dataDir) {
        if (!dataDir.exists()) return;
        File[] subDirs = dataDir.listFiles(File::isDirectory);
        if (subDirs == null) return;
        int migrated = 0, removed = 0;
        for (File dir : subDirs) {
            File resultFile = new File(dir, RESULT_JSON);
            if (!resultFile.exists()) continue;
            try {
                HeapAnalysisResult r = objectMapper.readValue(resultFile, HeapAnalysisResult.class);
                if (r == null || r.getFilename() == null || r.getFilename().isEmpty()) {
                    logger.warn("[Migrate-ResultJson] filename 없음 — 보존: {}", resultFile.getAbsolutePath());
                    continue;
                }
                if (!resultDetailRepository.existsByFilename(r.getFilename())) {
                    if (r.getDumpCreationTime() == null) {
                        reparseOverviewMeta(r);   // 구 누락분 백필 (기동마다 재파싱 방지)
                    }
                    saveResultDetailToDb(cloneWithoutLog(r));
                    if (!resultDetailRepository.existsByFilename(r.getFilename())) {
                        logger.warn("[Migrate-ResultJson] DB 저장 실패 — 파일 보존: {}", r.getFilename());
                        continue;
                    }
                    migrated++;
                }
                if (resultFile.delete()) {
                    removed++;
                } else {
                    logger.warn("[Migrate-ResultJson] 파일 삭제 실패: {}", resultFile.getAbsolutePath());
                }
            } catch (Exception e) {
                logger.warn("[Migrate-ResultJson] 이관 실패 — 파일 보존: {} ({})",
                        resultFile.getAbsolutePath(), e.getMessage());
            }
        }
        if (migrated > 0) {
            logger.info("[Migrate-ResultJson] {} 건을 analysis_result_detail 로 이관", migrated);
        }
        if (removed > 0) {
            logger.info("[Migrate-ResultJson] DB 저장 확인 후 레거시 {} 파일 {} 건 삭제", RESULT_JSON, removed);
        }
    }

    /**
     * 잔존 dominator-refs.json 사이드카 → analysis_dominator_refs 이관 후 파일 삭제.
     *
     * <p>{@link #migrateResultDirsToFilenameScheme} 이후이므로 디렉토리명 = 덤프 파일명이다.
     * result.json 이관과 동일 정책: **DB 저장이 확인된 경우에만** 파일을 지운다.
     * 전부-빈 사이드카는 저장하지 않고 파일만 정리한다(lazy 폴백 유지 — CLAUDE.md 함정 24).
     */
    private void migrateDominatorRefsToDb(File dataDir) {
        if (!dataDir.exists()) return;
        File[] subDirs = dataDir.listFiles(File::isDirectory);
        if (subDirs == null) return;
        int migrated = 0, removed = 0, skippedEmpty = 0;
        for (File dir : subDirs) {
            File sidecar = new File(dir, DOM_REFS_FILE);
            if (!sidecar.exists()) continue;
            String filename = dir.getName();
            try {
                if (!dominatorRefsRepository.existsByFilename(filename)) {
                    Map<String, Object> data = objectMapper.readValue(sidecar,
                            new tools.jackson.core.type.TypeReference<LinkedHashMap<String, Object>>() {});
                    Object refs = data.get("refs");
                    @SuppressWarnings("unchecked")
                    Map<String, Object> refsMap = (refs instanceof Map)
                            ? (Map<String, Object>) refs : Collections.emptyMap();
                    if (!hasAnyRefData(refsMap)) {
                        // 전부-빈 사이드카는 DB 에 옮기지 않는다 — lazy 경로를 가리는 회귀 원인
                        logger.warn("[Migrate-DomRefs] 전부-빈 사이드카 — DB 미저장 후 파일만 삭제: {}", filename);
                        skippedEmpty++;
                        if (sidecar.delete()) removed++;
                        continue;
                    }
                    saveDominatorRefsToDb(filename, data, refsMap.size());
                    if (!dominatorRefsRepository.existsByFilename(filename)) {
                        logger.warn("[Migrate-DomRefs] DB 저장 실패 — 파일 보존: {}", filename);
                        continue;
                    }
                    migrated++;
                }
                if (sidecar.delete()) {
                    removed++;
                } else {
                    logger.warn("[Migrate-DomRefs] 파일 삭제 실패: {}", sidecar.getAbsolutePath());
                }
            } catch (Exception e) {
                logger.warn("[Migrate-DomRefs] 이관 실패 — 파일 보존: {} ({})",
                        sidecar.getAbsolutePath(), e.getMessage());
            }
        }
        if (migrated > 0) {
            logger.info("[Migrate-DomRefs] {} 건을 analysis_dominator_refs 로 이관", migrated);
        }
        if (removed > 0) {
            logger.info("[Migrate-DomRefs] 레거시 {} 파일 {} 건 삭제 (전부-빈 미이관 {} 건 포함)",
                    DOM_REFS_FILE, removed, skippedEmpty);
        }
    }

    /**
     * 기존 결과 디렉토리(baseDir/{basename}/)를 data 디렉토리로 마이그레이션.
     */
    private void migrateOldResultDirs(File baseDir, File dataDir) {
        File[] subDirs = baseDir.listFiles(File::isDirectory);
        if (subDirs == null) return;
        int migrated = 0;
        for (File dir : subDirs) {
            String name = dir.getName();
            // tmp, data 디렉토리는 스킵
            if (name.equals(TMP_DIR_NAME) || name.equals("data")) continue;
            File resultFile = new File(dir, RESULT_JSON);
            if (!resultFile.exists()) continue;

            File target = new File(dataDir, name);
            if (target.exists()) {
                logger.debug("[Migrate] Target already exists, skipping: {}", target);
                continue;
            }
            try {
                Files.move(dir.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
                migrated++;
                logger.info("[Migrate] Moved result directory: {} → {}", dir.getAbsolutePath(), target.getAbsolutePath());
            } catch (IOException e) {
                // 다른 파일시스템이면 atomic move 실패 → copy + delete
                try {
                    copyDirectoryRecursively(dir.toPath(), target.toPath());
                    deleteDirectoryRecursively(dir);
                    migrated++;
                    logger.info("[Migrate] Copied result directory: {} → {}", dir.getAbsolutePath(), target.getAbsolutePath());
                } catch (Exception ex) {
                    logger.error("[Migrate] Failed to migrate {}: {}", name, ex.getMessage());
                }
            }
        }
        if (migrated > 0) {
            logger.info("[Migrate] Moved {} result directories to data/", migrated);
        }
    }

    private void copyDirectoryRecursively(Path source, Path target) throws IOException {
        Files.walk(source).forEach(s -> {
            try {
                Path t = target.resolve(source.relativize(s));
                if (Files.isDirectory(s)) {
                    if (!Files.exists(t)) Files.createDirectories(t);
                } else {
                    Files.copy(s, t, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    /**
     * 상위 디렉토리에 남아있는 .index/.threads 파일을 결과 디렉토리로 이동 (마이그레이션).
     */
    private void migrateStrayArtifacts(File baseDir) {
        File[] stray = baseDir.listFiles((d, n) ->
                n.endsWith(".index") || n.endsWith(".threads"));
        if (stray == null || stray.length == 0) return;
        int moved = 0;
        for (File f : stray) {
            // 파일명에서 base 추출: "tomcat_heapdump.a2s.index" → "tomcat_heapdump"
            String name = f.getName();
            int firstDot = name.indexOf('.');
            if (firstDot <= 0) continue;
            String base = name.substring(0, firstDot);
            // 결과 디렉토리는 파일명 스킴(확장자 포함)이므로 base 로 직접 조합할 수 없다 →
            // stripExtension(디렉토리명) 이 base 와 일치하는 디렉토리를 찾는다.
            File resultDir = findResultDirByBase(base);
            if (resultDir == null) continue;
            try {
                Files.move(f.toPath(), new File(resultDir, name).toPath(),
                        StandardCopyOption.REPLACE_EXISTING);
                moved++;
            } catch (IOException e) {
                logger.warn("[Migrate] Failed to move {}: {}", name, e.getMessage());
            }
        }
        if (moved > 0) {
            logger.info("[Migrate] Moved {} stray index/threads files to result directories", moved);
        }
    }

    /**
     * MAT 산출물 base 이름으로 결과 디렉토리를 역탐색.
     * 디렉토리는 파일명 스킴(확장자 포함)이라 base 만으로는 조합할 수 없다.
     * `X.hprof` / `X.hprof.gz` 처럼 base 가 겹치는 후보가 여럿이면 최근 수정본을 택한다.
     */
    private File findResultDirByBase(String base) {
        File[] dirs = new File(config.getDataDirectory()).listFiles(File::isDirectory);
        if (dirs == null) return null;
        File best = null;
        for (File d : dirs) {
            if (!stripExtension(d.getName()).equals(base)) continue;
            if (best == null || d.lastModified() > best.lastModified()) best = d;
        }
        return best;
    }

    private void migrateDumpFilesToNewDir() {
        File baseDir = new File(config.getHeapDumpDirectory());
        File dumpDir = dumpFilesDirectory();
        File[] oldFiles = baseDir.listFiles((d, n) -> isValidHeapDumpFile(n));
        if (oldFiles == null || oldFiles.length == 0) return;
        int moved = 0;
        for (File f : oldFiles) {
            try {
                Path dest = dumpDir.toPath().resolve(f.getName());
                if (!Files.exists(dest)) {
                    Files.move(f.toPath(), dest);
                    moved++;
                }
            } catch (IOException e) {
                logger.warn("[Migration] Failed to move {} to dumpfiles: {}", f.getName(), e.getMessage());
            }
        }
        if (moved > 0) {
            logger.info("[Migration] Moved {} dump files from root to dumpfiles/", moved);
        }
    }

    private File tmpDirectory() {
        return fileMgmt.tmpDirectory();
    }

    private File dumpFilesDirectory() {
        return fileMgmt.dumpFilesDirectory();
    }

    /**
     * 기존 캐시에 저장된 MAT HTML에서 &lt;body&gt; 내부만 추출하여 재정제.
     * 이전 버전에서 전체 HTML 문서가 저장된 경우를 처리.
     */
    private void sanitizeCachedHtml(HeapAnalysisResult r) {
        r.setOverviewHtml(extractBodyContent(r.getOverviewHtml()));
        r.setTopComponentsHtml(extractBodyContent(r.getTopComponentsHtml()));
        r.setSuspectsHtml(extractBodyContent(r.getSuspectsHtml()));
        if (r.getComponentDetailHtmlMap() != null && !r.getComponentDetailHtmlMap().isEmpty()) {
            r.getComponentDetailHtmlMap().replaceAll((k, v) -> extractBodyContent(v));
        }
        r.setHistogramHtml(extractBodyContent(r.getHistogramHtml()));
        r.setThreadOverviewHtml(extractBodyContent(r.getThreadOverviewHtml()));

        // componentDetailHtmlMap이 비어있으면 ZIP에서 재파싱 시도
        if (r.getComponentDetailHtmlMap() == null || r.getComponentDetailHtmlMap().isEmpty()) {
            reparsComponentDetails(r);
        }

        // componentDetailParsedMap이 비어있으면 기존 HTML에서 구조화 파싱
        if ((r.getComponentDetailParsedMap() == null || r.getComponentDetailParsedMap().isEmpty())
                && r.getComponentDetailHtmlMap() != null && !r.getComponentDetailHtmlMap().isEmpty()) {
            r.setComponentDetailParsedMap(new java.util.LinkedHashMap<>());
            for (java.util.Map.Entry<String, String> entry : r.getComponentDetailHtmlMap().entrySet()) {
                String key = entry.getKey();
                String className = key.contains("#") ? key.substring(0, key.lastIndexOf('#')) : key;
                com.heapdump.analyzer.model.ComponentDetailParsed parsed =
                        parser.parseComponentDetail(entry.getValue(), className);
                if (parsed.isParsedSuccessfully()) {
                    r.getComponentDetailParsedMap().put(key, parsed);
                }
            }
            if (!r.getComponentDetailParsedMap().isEmpty()) {
                logger.info("Lazy-parsed {} component details for {}", r.getComponentDetailParsedMap().size(), r.getFilename());
            }
        }

        // histogramHtml이 없으면 ZIP에서 재추출 시도
        if (r.getHistogramHtml() == null || r.getHistogramHtml().isEmpty()) {
            reparseActions(r);
        }

        // suspects stacktrace 페이지 경로 재파싱 (기존 result.json에 없는 경우)
        reparseSuspectsStacktrace(r);

        // keyword 기능 도입 이전 result.json 은 keywords 가 null → ZIP 에서 재추출 + 잘린 description 복구
        reparseSuspectsMeta(r);

        // classLoaderCount/gcRootCount가 0이거나 dumpCreationTime이 없으면 Overview ZIP에서 재파싱
        if (r.getClassLoaderCount() == 0 && r.getGcRootCount() == 0 || r.getDumpCreationTime() == null) {
            reparseOverviewMeta(r);
        }

        // dominatorTreeEntries가 없거나, 구버전 파서가 남긴 배열 내용 미리보기(점 나열)가
        // className에 섞여 있으면 Query ZIP에서 재파싱 (현재 파서가 점 아티팩트 제거)
        if (r.getDominatorTreeEntries() == null || r.getDominatorTreeEntries().isEmpty()
                || hasDominatorNamePreviewArtifact(r.getDominatorTreeEntries())) {
            reparseDominatorTree(r);
        }

        // .threads 파일 로드
        loadThreadStacksText(r);
    }

    /** 구버전 파서가 className에 남긴 MAT 배열 내용 미리보기(연속 점) 잔존 여부 검사 */
    private boolean hasDominatorNamePreviewArtifact(
            java.util.List<com.heapdump.analyzer.model.DominatorTreeEntry> entries) {
        for (com.heapdump.analyzer.model.DominatorTreeEntry e : entries) {
            String name = e.getClassName();
            if (name != null && name.contains("..")) return true;
        }
        return false;
    }

    private void reparseDominatorTree(HeapAnalysisResult r) {
        if (r.getFilename() == null) return;
        String baseName = stripExtension(r.getFilename());
        File resultDir = resultDirectory(r.getFilename());
        if (!resultDir.exists()) return;
        try {
            MatParseResult tmp = new MatParseResult();
            parser.reparseDominatorTree(resultDir.getAbsolutePath(), baseName, tmp);
            if (!tmp.getDominatorTreeEntries().isEmpty()) {
                r.setDominatorTreeEntries(tmp.getDominatorTreeEntries());
                logger.info("Re-extracted {} dominator tree entries for {}",
                        tmp.getDominatorTreeEntries().size(), r.getFilename());
            }
        } catch (Exception e) {
            logger.debug("Could not re-extract dominator tree for {}: {}", r.getFilename(), e.getMessage());
        }
    }

    private void reparseDominatorReferences(HeapAnalysisResult r) {
        if (r.getFilename() == null) return;
        if (r.getDominatorTreeEntries() == null || r.getDominatorTreeEntries().isEmpty()) return;
        // 이미 ref 가 채워져 있으면 스킵
        boolean alreadyPopulated = r.getDominatorTreeEntries().stream()
                .limit(50)
                .anyMatch(d -> (d.getIncomingRefs() != null && !d.getIncomingRefs().isEmpty())
                            || (d.getOutgoingRefs() != null && !d.getOutgoingRefs().isEmpty()));
        if (alreadyPopulated) return;

        String baseName = stripExtension(r.getFilename());
        File resultDir = resultDirectory(r.getFilename());
        if (!resultDir.exists()) return;
        try {
            MatParseResult tmp = new MatParseResult();
            tmp.setDominatorTreeEntries(r.getDominatorTreeEntries());
            parser.reparseDominatorReferences(resultDir.getAbsolutePath(), baseName, tmp, 50, 50);
        } catch (Exception e) {
            logger.debug("Could not re-extract dominator refs for {}: {}", r.getFilename(), e.getMessage());
        }
    }

    /**
     * 기존 캐시에 componentDetailHtmlMap이 없을 때 ZIP에서 재추출.
     */
    private void reparsComponentDetails(HeapAnalysisResult r) {
        if (r.getFilename() == null) return;
        String baseName = stripExtension(r.getFilename());
        File resultDir = resultDirectory(r.getFilename());
        if (!resultDir.exists()) return;
        try {
            MatParseResult tmp = new MatParseResult();
            tmp.setTotalHeapSize(r.getTotalHeapSize());
            tmp.setTopMemoryObjects(r.getTopMemoryObjects());
            // parser.parse는 전체 파싱이므로 ZIP만 직접 처리
            parser.reparseComponentDetails(resultDir.getAbsolutePath(), baseName, tmp);
            if (!tmp.getComponentDetailHtmlMap().isEmpty()) {
                r.setComponentDetailHtmlMap(tmp.getComponentDetailHtmlMap());
                if (!tmp.getComponentDetailParsedMap().isEmpty()) {
                    r.setComponentDetailParsedMap(tmp.getComponentDetailParsedMap());
                }
                logger.info("Re-extracted {} component detail pages for {}",
                        tmp.getComponentDetailHtmlMap().size(), r.getFilename());
            }
        } catch (Exception e) {
            logger.debug("Could not re-extract component details for {}: {}", r.getFilename(), e.getMessage());
        }
    }

    /**
     * 기존 캐시에 histogramHtml/threadOverviewHtml이 없을 때 ZIP에서 재추출.
     */
    private void reparseActions(HeapAnalysisResult r) {
        if (r.getFilename() == null) return;
        String baseName = stripExtension(r.getFilename());
        File resultDir = resultDirectory(r.getFilename());
        if (!resultDir.exists()) return;
        try {
            MatParseResult tmp = new MatParseResult();
            parser.reparseActions(resultDir.getAbsolutePath(), baseName, tmp);
            if (tmp.getHistogramHtml() != null && !tmp.getHistogramHtml().isEmpty()) {
                r.setHistogramHtml(tmp.getHistogramHtml());
                // Overview 재추출은 25행뿐 — 확장 쿼리로 얻은 500행을 줄이지 않는다(2026-09-13)
                int existing = r.getHistogramEntries() == null ? 0 : r.getHistogramEntries().size();
                if (tmp.getHistogramEntries().size() >= existing) {
                    r.setHistogramEntries(tmp.getHistogramEntries());
                    r.setTotalHistogramClasses(tmp.getTotalHistogramClasses());
                }
            }
            if (tmp.getThreadOverviewHtml() != null && !tmp.getThreadOverviewHtml().isEmpty()) {
                r.setThreadOverviewHtml(tmp.getThreadOverviewHtml());
                r.setThreadInfos(tmp.getThreadInfos());
            }
        } catch (Exception e) {
            logger.debug("Could not re-extract actions for {}: {}", r.getFilename(), e.getMessage());
        }
    }

    private void reparseSuspectsStacktrace(HeapAnalysisResult r) {
        if (r.getLeakSuspects() == null || r.getLeakSuspects().isEmpty()) return;
        boolean anyMissing = r.getLeakSuspects().stream()
                .allMatch(s -> s.getStacktracePage() == null && s.getStacktraceLocalVarsPage() == null);
        if (!anyMissing) return;
        if (r.getFilename() == null) return;
        String baseName = stripExtension(r.getFilename());
        File resultDir = resultDirectory(r.getFilename());
        if (!resultDir.exists()) return;
        try {
            MatParseResult tmp = new MatParseResult();
            parser.reparseSuspects(resultDir.getAbsolutePath(), baseName, tmp);
            if (tmp.getLeakSuspects() != null && tmp.getLeakSuspects().size() == r.getLeakSuspects().size()) {
                for (int i = 0; i < r.getLeakSuspects().size(); i++) {
                    LeakSuspect orig = r.getLeakSuspects().get(i);
                    LeakSuspect fresh = tmp.getLeakSuspects().get(i);
                    if (orig.getStacktracePage() == null && fresh.getStacktracePage() != null) {
                        orig.setStacktracePage(fresh.getStacktracePage());
                    }
                    if (orig.getStacktraceLocalVarsPage() == null && fresh.getStacktraceLocalVarsPage() != null) {
                        orig.setStacktraceLocalVarsPage(fresh.getStacktraceLocalVarsPage());
                    }
                }
            }
        } catch (Exception e) {
            logger.debug("Could not re-extract suspects stacktrace for {}: {}", r.getFilename(), e.getMessage());
        }
    }

    /**
     * keyword 추출 기능 도입(2026-05) 이전에 생성된 result.json 은 leakSuspects[].keywords 가 null 이고
     * description 이 구버전 500자 캡으로 잘려 있다. 해당 결과를 캐시 복원 시 _Leak_Suspects.zip 에서 재추출하여
     * keywords 백필 + (재추출 description 이 더 길면) description 교체. 인메모리 캐시만 갱신(reparse* 패턴 동일).
     */
    private void reparseSuspectsMeta(HeapAnalysisResult r) {
        if (r.getLeakSuspects() == null || r.getLeakSuspects().isEmpty()) return;
        boolean anyMissingKeywords = r.getLeakSuspects().stream()
                .anyMatch(s -> s.getKeywords() == null || s.getKeywords().isEmpty());
        if (!anyMissingKeywords) return;
        if (r.getFilename() == null) return;
        String baseName = stripExtension(r.getFilename());
        File resultDir = resultDirectory(r.getFilename());
        if (!resultDir.exists()) return;
        try {
            MatParseResult tmp = new MatParseResult();
            parser.reparseSuspects(resultDir.getAbsolutePath(), baseName, tmp);
            if (tmp.getLeakSuspects() != null && tmp.getLeakSuspects().size() == r.getLeakSuspects().size()) {
                int backfilled = 0;
                for (int i = 0; i < r.getLeakSuspects().size(); i++) {
                    LeakSuspect orig = r.getLeakSuspects().get(i);
                    LeakSuspect fresh = tmp.getLeakSuspects().get(i);
                    if ((orig.getKeywords() == null || orig.getKeywords().isEmpty())
                            && fresh.getKeywords() != null && !fresh.getKeywords().isEmpty()) {
                        orig.setKeywords(fresh.getKeywords());
                        backfilled++;
                    }
                    // 구버전 description(500자 잘림 또는 푸터 혼입)을 현재 파서의 정규 재추출 본문으로 교체.
                    // 백필 자체가 keyword 누락(구버전) 조건에서만 동작하므로 fresh 가 권위 있는 값.
                    if (fresh.getDescription() != null && !fresh.getDescription().isEmpty()) {
                        orig.setDescription(fresh.getDescription());
                    }
                }
                if (backfilled > 0) {
                    logger.info("Backfilled keywords for {} suspect(s) of {}", backfilled, r.getFilename());
                }
            }
        } catch (Exception e) {
            logger.debug("Could not backfill suspects meta for {}: {}", r.getFilename(), e.getMessage());
        }
    }

    private void reparseOverviewMeta(HeapAnalysisResult r) {
        if (r.getFilename() == null) return;
        String baseName = stripExtension(r.getFilename());
        File resultDir = resultDirectory(r.getFilename());
        if (!resultDir.exists()) return;
        try {
            MatParseResult tmp = new MatParseResult();
            parser.reparseOverviewMeta(resultDir.getAbsolutePath(), baseName, tmp);
            if (tmp.getClassLoaderCount() > 0) r.setClassLoaderCount(tmp.getClassLoaderCount());
            if (tmp.getGcRootCount() > 0) r.setGcRootCount(tmp.getGcRootCount());
            if (r.getDumpCreationTime() == null && (tmp.getDumpDate() != null || tmp.getDumpTime() != null)) {
                r.setDumpCreationTime(parseDumpCreationTime(tmp.getDumpDate(), tmp.getDumpTime()));
            }
        } catch (Exception e) {
            logger.debug("Could not re-extract overview meta for {}: {}", r.getFilename(), e.getMessage());
        }
    }

    /**
     * .threads 파일을 찾아 threadStacksText에 로드.
     */
    private void loadThreadStacksText(HeapAnalysisResult r) {
        if (r.getFilename() == null) return;
        String baseName = stripExtension(r.getFilename());
        // 결과 디렉토리 우선, 없으면 상위 디렉토리에서 탐색
        File threadsFile = new File(resultDirectory(r.getFilename()), baseName + ".threads");
        if (!threadsFile.exists()) {
            threadsFile = new File(config.getHeapDumpDirectory(), baseName + ".threads");
        }
        if (threadsFile.exists() && threadsFile.isFile()) {
            try {
                String content = new String(Files.readAllBytes(threadsFile.toPath()),
                        java.nio.charset.StandardCharsets.UTF_8);
                r.setThreadStacksText(content);
                matchThreadStackTraces(r, content);
                logger.debug("Loaded .threads file for {}: {} chars", r.getFilename(), content.length());
            } catch (IOException e) {
                logger.debug("Failed to read .threads file for {}: {}", r.getFilename(), e.getMessage());
            }
        }
    }

    /**
     * .threads 파일 내용을 파싱하여 각 ThreadInfo에 스택트레이스를 매칭합니다.
     * 형식: "Thread 0xADDRESS\n  at method...\n  ...\n\n  locals:\n  ..."
     */
    private void matchThreadStackTraces(HeapAnalysisResult r, String threadsText) {
        if (r.getThreadInfos() == null || r.getThreadInfos().isEmpty()) return;

        // 주소 → ThreadInfo 매핑
        Map<String, com.heapdump.analyzer.model.ThreadInfo> addrMap = new java.util.HashMap<>();
        for (com.heapdump.analyzer.model.ThreadInfo ti : r.getThreadInfos()) {
            if (ti.getAddress() != null && !ti.getAddress().isEmpty()) {
                addrMap.put(ti.getAddress().toLowerCase(), ti);
            }
        }

        // .threads 파일을 "Thread 0x..." 단위로 분할
        String[] blocks = threadsText.split("(?=Thread 0x)");
        int matched = 0;
        for (String block : blocks) {
            block = block.trim();
            if (!block.startsWith("Thread 0x")) continue;

            // 주소 추출
            java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                    "Thread (0x[0-9a-fA-F]+)").matcher(block);
            if (!m.find()) continue;
            String addr = m.group(1).toLowerCase();

            com.heapdump.analyzer.model.ThreadInfo ti = addrMap.get(addr);
            if (ti == null) continue;

            // 스택트레이스만 추출 (locals: 이전까지)
            String stackPart = block;
            int localsIdx = stackPart.indexOf("locals:");
            if (localsIdx > 0) {
                stackPart = stackPart.substring(0, localsIdx).trim();
            }

            // 첫 줄(Thread 0x...) 제거하고 "at ..." 부분만
            int firstNewline = stackPart.indexOf('\n');
            if (firstNewline > 0) {
                stackPart = stackPart.substring(firstNewline + 1).trim();
            }

            if (!stackPart.isEmpty()) {
                ti.setStackTrace(stackPart);
                matched++;
            }
        }
        logger.debug("Matched {} thread stack traces out of {} threads", matched, r.getThreadInfos().size());
        detectOomInThreads(r);
    }

    /**
     * 각 ThreadInfo 의 stackTrace 에서 OutOfMemoryError 를 감지하여 oom=true 로 표시하고,
     * OOM 종류를 oomType 에 저장한다. 매번 idempotent. 감지/분류는 {@link com.heapdump.analyzer.util.OomDetector} 에 위임.
     *
     * <p>우선순위: 힙에서 추출한 정확한 메시지({@code result.oomDetailMessage}, preallocated 배제됨)가 있으면
     * 그 값을 OOM 스레드에 적용(정확), 없으면 스택 시그니처 기반 "(추정)" 값을 사용한다.
     */
    private void detectOomInThreads(HeapAnalysisResult result) {
        if (result == null) return;
        java.util.List<com.heapdump.analyzer.model.ThreadInfo> threads = result.getThreadInfos();
        if (threads == null || threads.isEmpty()) return;
        String exact = result.getOomDetailMessage();
        boolean hasExact = exact != null && !exact.trim().isEmpty();
        int oomCount = 0, inferredCount = 0;
        for (com.heapdump.analyzer.model.ThreadInfo ti : threads) {
            com.heapdump.analyzer.util.OomDetector.Result r =
                    com.heapdump.analyzer.util.OomDetector.detect(ti.getStackTrace());
            if (r.oom) {
                ti.setOom(true);
                if (hasExact) {
                    ti.setOomType(exact);            // 힙에서 추출한 정확한 종류
                } else {
                    ti.setOomType(r.displayType);    // 스택 시그니처 기반 추정 (또는 명시 메시지)
                    if (r.inferred) inferredCount++;
                }
                oomCount++;
            } else if (ti.isOom()) {
                // 스택에 OutOfMemoryError.<init> 프레임은 없지만 enrich/영속화로 이미 OOM 으로 식별된 스레드
                // (예: 네이티브 스레드 생성 실패 — Thread.start0 만 보이고 <init> 없음). 표시 유지.
                String cur = ti.getOomType();
                if (cur == null || cur.isEmpty()) ti.setOomType(hasExact ? exact : null);
                oomCount++;
            } else {
                ti.setOom(false);
                ti.setOomType(null);
            }
        }
        if (oomCount > 0) {
            logger.info("[OOM] Detected OutOfMemoryError in {} thread(s) — {}",
                    oomCount, hasExact ? ("exact type from heap: " + exact)
                                       : (inferredCount + " subtype inferred from stack"));
        }
    }

    /**
     * 실제 throw 된 OOM 의 정확한 종류를 힙에서 추출한다.
     *
     * <p>JVM 은 OOM 발생 시 추가 할당을 피하려 OutOfMemoryError 인스턴스들("Java heap space" /
     * "GC overhead limit exceeded" / "Metaspace" / "Requested array size exceeds VM limit" 등)을
     * <b>미리 만들어둔다(preallocated)</b>. 따라서 단순히 모든 OOM 인스턴스의 메시지를 읽으면 실제
     * 발생한 OOM 을 알 수 없다(모든 종류가 항상 존재). 실제 throw 된 OOM 은 스레드 스택의 local 변수로
     * 참조되므로, OQL 로 얻은 (OOM 인스턴스 주소 → detailMessage) 맵과 .threads 의 local objectId
     * 집합의 <b>교집합</b>을 구해 정확한 메시지를 추출한다.
     *
     * <p>또한 스택에 {@code OutOfMemoryError.<init>} 프레임이 없어 {@link #detectOomInThreads} 가
     * 놓치는 OOM 종류 — 대표적으로 <b>"unable to create new native thread"</b>(네이티브 메서드
     * {@code Thread.start0} 에서 VM 이 직접 throw) — 도, OOM 인스턴스가 해당 스레드의 local 로
     * 참조되므로 OOM-prone 프레임을 가진 스레드를 직접 oom=true 로 표시한다. ("Direct buffer memory" 는
     * {@code Bits.reserveMemory} 의 Java {@code new OutOfMemoryError} 라 스택에 {@code <init>} 가
     * 있어 이미 감지되지만, 동일 경로로 함께 보강한다.)
     *
     * @param result   OOM 가능성이 있는 결과 (threadStacksText 로드 완료 상태)
     * @param dumpFile tmp 의 힙 덤프 파일
     * @param resultDir .index/.threads 가 위치한 결과 디렉토리
     */
    /** 스레드 중 OOM-prone 프레임(네이티브 스레드 생성/다이렉트 버퍼)을 가진 것이 있는지 — enrich 실행 트리거. */
    private boolean hasOomProneThread(HeapAnalysisResult result) {
        if (result == null || result.getThreadInfos() == null) return false;
        for (com.heapdump.analyzer.model.ThreadInfo ti : result.getThreadInfos()) {
            if (com.heapdump.analyzer.util.OomDetector.hasOomProneFrames(ti.getStackTrace())) return true;
        }
        return false;
    }

    private void enrichThrownOomMessage(HeapAnalysisResult result, File dumpFile, File resultDir) {
        try {
            if (result == null) return;
            String threadsText = result.getThreadStacksText();
            if (threadsText == null || threadsText.isEmpty()) return;

            // 1) 스레드별 local 주소 집합 (Thread 0x... 블록 단위) + 전역 합집합
            java.util.Map<String, java.util.Set<Long>> threadLocals = parseThreadLocalsByThread(threadsText);
            java.util.Set<Long> allLocals = new java.util.HashSet<>();
            for (java.util.Set<Long> s : threadLocals.values()) allLocals.addAll(s);
            if (allLocals.isEmpty()) return;

            // 2) OQL 실행 — 격리된 임시 디렉토리(덤프 심볼릭 링크 + 인덱스 복사)에서 쿼리
            File queryZip = runOomDetailQuery(dumpFile, resultDir);
            if (queryZip == null || !queryZip.exists()) return;

            // 3) (OOM 인스턴스 주소 → 메시지) 파싱 후 임시 디렉토리 정리
            java.util.Map<Long, String> oomInstances = parseOomQueryZip(queryZip);
            try { deleteDirectoryRecursively(queryZip.getParentFile()); }
            catch (Exception e) { logger.warn("[OOM] 쿼리 임시 디렉토리 정리 실패 ({}): {}", queryZip.getParentFile(), e.toString()); }
            if (oomInstances.isEmpty()) return;

            // 4) 메시지 추출 — 스레드가 실제 참조하는(=throw 된) OOM 인스턴스만 카운트
            //    (uncaughtException 핸들러가 보유한 것도 메시지 산정에는 포함)
            java.util.Map<String, Integer> freq = new java.util.LinkedHashMap<>();
            for (java.util.Map.Entry<Long, String> e : oomInstances.entrySet()) {
                if (!allLocals.contains(e.getKey())) continue;
                String msg = e.getValue();
                if (msg == null || msg.isEmpty() || "null".equalsIgnoreCase(msg)) continue;
                freq.merge(msg, 1, Integer::sum);
            }
            if (freq.isEmpty()) {
                logger.info("[OOM] No thread-referenced OOM instance for {} — keeping inferred type", result.getFilename());
                return;
            }

            // 5) 가장 빈번한 메시지를 대표값으로
            String primary = null; int best = -1;
            for (java.util.Map.Entry<String, Integer> e : freq.entrySet()) {
                if (e.getValue() > best) { best = e.getValue(); primary = e.getKey(); }
            }
            result.setOomDetailMessage(primary);
            logger.info("[OOM] Exact OOM type from heap for {}: '{}' (thrown candidates: {})",
                    result.getFilename(), primary, freq.keySet());

            // 6) 스택에 OutOfMemoryError.<init> 프레임이 없어 detect() 가 놓친 OOM 스레드 직접 표시:
            //    OOM-prone 프레임(Thread.start0 / Bits.reserveMemory 등)을 가지고 + OOM 인스턴스를
            //    local 로 참조하는 스레드만 oom=true (핸들러 스레드 과다표시 방지).
            int flagged = 0;
            if (result.getThreadInfos() != null) {
                for (com.heapdump.analyzer.model.ThreadInfo ti : result.getThreadInfos()) {
                    if (ti.isOom()) continue;  // detect() 가 이미 표시
                    if (!com.heapdump.analyzer.util.OomDetector.hasOomProneFrames(ti.getStackTrace())) continue;
                    String addr = ti.getAddress() != null ? ti.getAddress().toLowerCase() : null;
                    java.util.Set<Long> locals = addr != null ? threadLocals.get(addr) : null;
                    if (locals == null) continue;
                    String refMsg = null;
                    for (Long la : locals) {
                        String m = oomInstances.get(la);
                        if (m != null && !m.isEmpty() && !"null".equalsIgnoreCase(m)) { refMsg = m; break; }
                    }
                    if (refMsg != null) {
                        ti.setOom(true);
                        ti.setOomType(refMsg);
                        flagged++;
                    }
                }
            }
            if (flagged > 0) {
                logger.info("[OOM] Flagged {} additional OOM thread(s) via local-ref (no <init> frame, e.g. native thread)", flagged);
            }

            // 7) 스레드 oomType 재적용 (정확 메시지 반영, 6 에서 표시한 스레드는 유지)
            detectOomInThreads(result);
        } catch (Exception e) {
            logger.warn("[OOM] Exact OOM message extraction failed for {}: {}",
                    result != null ? result.getFilename() : "?", e.getMessage());
        }
    }

    /**
     * .threads 를 "Thread 0x..." 블록 단위로 나눠 각 스레드 주소(소문자 hex)별 local objectId 집합을 만든다.
     * 반환 키는 ThreadInfo.getAddress() 와 매칭되는 "0x..." 형식.
     */
    private java.util.Map<String, java.util.Set<Long>> parseThreadLocalsByThread(String threadsText) {
        java.util.Map<String, java.util.Set<Long>> map = new java.util.HashMap<>();
        java.util.regex.Pattern localP = java.util.regex.Pattern.compile("objectId=0x([0-9a-fA-F]+)");
        for (String block : threadsText.split("(?=Thread 0x)")) {
            java.util.regex.Matcher hm = java.util.regex.Pattern.compile("Thread (0x[0-9a-fA-F]+)").matcher(block);
            if (!hm.find()) continue;
            String addr = hm.group(1).toLowerCase();
            java.util.Set<Long> locals = new java.util.HashSet<>();
            java.util.regex.Matcher lm = localP.matcher(block);
            while (lm.find()) {
                try { locals.add(Long.parseUnsignedLong(lm.group(1), 16)); }
                catch (NumberFormatException e) { logger.debug("[OOM] 스레드 로컬 주소 파싱 실패 — 건너뜀: {}", lm.group(1)); }
            }
            if (!locals.isEmpty()) map.put(addr, locals);
        }
        return map;
    }

    /**
     * OOM detailMessage 추출용 OQL 을 격리된 임시 디렉토리에서 실행하고 결과 `_Query.zip` 을 반환.
     * 인덱스는 복사(작음), 덤프는 심볼릭 링크(큼)하여 원본 아티팩트를 건드리지 않는다.
     */
    private File runOomDetailQuery(File dumpFile, File resultDir) {
        File qdir = null;
        try {
            String dumpName = dumpFile.getName();
            String base = stripExtension(dumpName);
            qdir = new File(tmpDirectory(), "oomq-" + base + "-" + System.nanoTime());
            Files.createDirectories(qdir.toPath());

            // 덤프: 심볼릭 링크 (104MB 복사 회피)
            java.nio.file.Path linkDump = new File(qdir, dumpName).toPath();
            Files.createSymbolicLink(linkDump, dumpFile.getAbsoluteFile().toPath());

            // 인덱스/threads: 복사 (MAT 가 재기록해도 원본 보호)
            File[] idx = resultDir.listFiles((d, n) ->
                    n.startsWith(base + ".") && (n.endsWith(".index") || n.endsWith(".threads")));
            if (idx == null || idx.length == 0) {
                logger.warn("[OOM] No index files in {} for OQL — skipping exact extraction", resultDir.getName());
                deleteDirectoryRecursively(qdir);
                return null;
            }
            for (File f : idx) {
                Files.copy(f.toPath(), new File(qdir, f.getName()).toPath(), StandardCopyOption.REPLACE_EXISTING);
            }

            String oql = "oql \"SELECT o.@objectAddress, toString(o.detailMessage) FROM java.lang.OutOfMemoryError o\"";
            runMatSingleQuery(linkDump.toString(), qdir, oql, 120);

            File zip = new File(qdir, base + "_Query.zip");
            return zip.exists() ? zip : null;
        } catch (Exception e) {
            logger.warn("[OOM] OQL query run failed: {}", e.getMessage());
            if (qdir != null) {
                try { deleteDirectoryRecursively(qdir); }
                catch (Exception cleanupErr) { logger.warn("[OOM] 쿼리 임시 디렉토리 정리 실패 ({}): {}", qdir, cleanupErr.toString()); }
            }
            return null;
        }
    }

    /** OQL `_Query.zip` 의 index.html 표에서 (주소 → detailMessage) 맵을 파싱. */
    private java.util.Map<Long, String> parseOomQueryZip(File zip) {
        java.util.Map<Long, String> map = new java.util.LinkedHashMap<>();
        java.util.regex.Pattern addrP = java.util.regex.Pattern.compile("^([0-9,]+)");
        forEachQueryZipRow(zip, "[OOM] Failed to parse OQL query zip: {}", cells -> {
            if (cells.size() < 2) return;
            java.util.regex.Matcher am = addrP.matcher(cells.get(0));
            if (!am.find()) return;               // 헤더("o.@objectAddress")/푸터("Total:") 행 제외
            String digits = am.group(1).replace(",", "");
            if (digits.isEmpty()) return;
            long addr;
            try { addr = Long.parseLong(digits); }
            catch (NumberFormatException ex) {
                try { addr = Long.parseUnsignedLong(digits); } catch (Exception ex2) { return; }
            }
            map.put(addr, cells.get(1));
        });
        return map;
    }

    /** `_Query.zip` 의 index.html 표를 행 단위 셀 목록(태그 제거·공백 정규화)으로 순회. 실패 시 warn 후 종료. */
    private void forEachQueryZipRow(File zip, String warnFormat,
                                    java.util.function.Consumer<java.util.List<String>> rowConsumer) {
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(zip)) {
            java.util.zip.ZipEntry idx = null;
            java.util.Enumeration<? extends java.util.zip.ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                java.util.zip.ZipEntry e = en.nextElement();
                if (e.getName().endsWith("index.html")) { idx = e; break; }
            }
            if (idx == null) return;
            String html;
            try (java.io.InputStream is = zf.getInputStream(idx)) {
                html = new String(is.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            }
            java.util.regex.Matcher rows = java.util.regex.Pattern
                    .compile("<tr[^>]*>(.*?)</tr>", java.util.regex.Pattern.DOTALL).matcher(html);
            java.util.regex.Pattern cellP = java.util.regex.Pattern
                    .compile("<t[dh][^>]*>(.*?)</t[dh]>", java.util.regex.Pattern.DOTALL);
            while (rows.find()) {
                java.util.List<String> cells = new java.util.ArrayList<>();
                java.util.regex.Matcher cm = cellP.matcher(rows.group(1));
                while (cm.find()) {
                    cells.add(cm.group(1).replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim());
                }
                rowConsumer.accept(cells);
            }
        } catch (Exception e) {
            logger.warn(warnFormat, e.getMessage());
        }
    }

    /**
     * System Properties 추출. 두 단계로 시도한다.
     *
     * <p>1차(주): System_Overview.zip 의 {@code System_Properties*.html} 파싱.
     *    Overview 리포트는 메인 MAT 분석에서 항상 생성되며 WebLogic·JEUS·Tomcat 등
     *    모든 벤더에서 안정적으로 동작한다.
     *
     * <p>2차(폴백): MAT {@code system_properties} 단독 쿼리. Overview 파싱이 실패하거나
     *    System_Properties 섹션이 없을 때만 실행한다.
     *
     * <p>실패해도 분석 전체에는 영향 없음 (빈 맵 유지).
     */
    private void enrichSystemProperties(HeapAnalysisResult result, File dumpFile, File resultDir) {
        String base = stripExtension(dumpFile.getName());

        // ── 1차: System_Overview.zip 내 System_Properties 페이지 파싱 ────────────────
        try {
            java.util.Map<String, String> props = parser.parseSystemProperties(
                    resultDir.getAbsolutePath(), base);
            if (!props.isEmpty()) {
                result.setSystemProperties(props);
                logger.info("[SysProp] Extracted {} system properties from overview ZIP for {}",
                        props.size(), result.getFilename());
                return;
            }
            logger.debug("[SysProp] Overview ZIP has no system_properties page for {}", result.getFilename());
        } catch (Exception e) {
            logger.debug("[SysProp] Overview parsing failed for {}: {}", result.getFilename(), e.getMessage());
        }

        // ── 2차 폴백: MAT system_properties 단독 쿼리 ────────────────────────────────
        File qdir = null;
        try {
            String dumpName = dumpFile.getName();
            qdir = new File(tmpDirectory(), "sysprop-" + base + "-" + System.nanoTime());
            Files.createDirectories(qdir.toPath());

            java.nio.file.Path linkDump = new File(qdir, dumpName).toPath();
            Files.createSymbolicLink(linkDump, dumpFile.getAbsoluteFile().toPath());

            File[] idx = resultDir.listFiles((d, n) ->
                    n.startsWith(base + ".") && (n.endsWith(".index") || n.endsWith(".threads")));
            if (idx == null || idx.length == 0) {
                logger.warn("[SysProp] No index files in {} — skipping MAT query fallback", resultDir.getName());
                deleteDirectoryRecursively(qdir);
                return;
            }
            for (File f : idx) {
                Files.copy(f.toPath(), new File(qdir, f.getName()).toPath(), StandardCopyOption.REPLACE_EXISTING);
            }

            String matOut = runMatSingleQuery(linkDump.toString(), qdir, "system_properties", 120);

            // zip 이름: 정확한 이름 → qdir 내 *_Query.zip 폴백
            File zip = new File(qdir, base + "_Query.zip");
            if (!zip.exists()) {
                File[] candidates = qdir.listFiles((d, n) -> n.endsWith("_Query.zip"));
                if (candidates != null && candidates.length > 0) {
                    zip = candidates[0];
                    logger.debug("[SysProp] Zip found via fallback search: {}", zip.getName());
                } else {
                    logger.warn("[SysProp] Query zip not found for {} — MAT output: {}",
                            result.getFilename(),
                            matOut.substring(0, Math.min(500, matOut.length())).trim());
                }
            }
            if (zip.exists()) {
                java.util.Map<String, String> props = parseSystemPropertiesZip(zip);
                if (!props.isEmpty()) {
                    result.setSystemProperties(props);
                    logger.info("[SysProp] Extracted {} system properties via MAT query for {}",
                            props.size(), result.getFilename());
                } else {
                    logger.warn("[SysProp] MAT query zip parsed but empty for {} — MAT output: {}",
                            result.getFilename(),
                            matOut.substring(0, Math.min(500, matOut.length())).trim());
                }
            }
        } catch (Exception e) {
            logger.warn("[SysProp] System properties extraction failed for {}: {}",
                    result != null ? result.getFilename() : "?", e.getMessage());
        } finally {
            if (qdir != null) {
                try { deleteDirectoryRecursively(qdir); }
                catch (Exception cleanupErr) { logger.warn("[SysProp] 쿼리 임시 디렉토리 정리 실패 ({}): {}", qdir, cleanupErr.toString()); }
            }
        }
    }

    // ── Class Histogram 500행 확장 ───────────────────────────────────────────────

    /** histogram 단독 쿼리 타임아웃. reopen ~4초 + histogram(인덱스 기반) — 대형 덤프 여유 포함. */
    private static final long HISTOGRAM_QUERY_TIMEOUT_SECONDS = 180L;

    /**
     * Overview 리포트의 class_histogram 은 MAT 기본 한도 25행뿐이다. 분석 직후(tmp 덤프·인덱스 존재 구간)
     * 격리 디렉토리에서 {@code histogram} 단독 쿼리(query.xml limit 500)를 1회 더 돌려 500행으로 바꾼다.
     *
     * <p>⚠ 결과 ZIP 이름이 항상 {@code {base}_Query.zip} 이라 결과 디렉토리의 dominator 쿼리 ZIP 과 겹친다 —
     * 반드시 {@code tmp/histq-*} 격리 디렉토리에서 실행한다. 리포트 옵션 두 개는 필수: 없으면 Retained 열이 없고
     * (열 3개 → {@code -sort_column=#3} 이 범위 밖으로 MAT 자체가 실패) 정렬이 shallow 라 Overview 와 Top-N 이 다르다.
     *
     * <p>실패·타임아웃·결과 축소 시 Overview 25행을 그대로 두고 WARN 만 남긴다 — 분석 상태는 절대 바꾸지 않는다.
     * 취소(인터럽트)는 플래그를 되살려 바깥 흐름에 넘긴다.
     */
    private void enrichWideHistogram(HeapAnalysisResult result, File dumpFile, File resultDir, String base) {
        if (!config.isHistogramWideQueryEnabled()) return;
        File qdir = new File(tmpDirectory(), "histq-" + base + "-" + System.nanoTime());
        long t0 = System.currentTimeMillis();
        try {
            Files.createDirectories(qdir.toPath());
            File workHprof = linkMatInputs(qdir, resultDir, dumpFile, base);   // index symlink + mtime 정렬(함정 24)
            runMatSingleQuery(workHprof.getAbsolutePath(), qdir, "histogram", HISTOGRAM_QUERY_TIMEOUT_SECONDS,
                    List.of("-derived_data_column=_default_=APPROXIMATE", "-sort_column=#3"));
            File zip = new File(qdir, base + "_Query.zip");
            if (!zip.exists()) {
                logger.warn("[Histogram] 확장 쿼리 ZIP 없음 — Overview 행 유지: {}", result.getFilename());
                return;
            }
            MatReportParser.HistogramParse hp = parser.parseHistogramQueryZip(zip);
            int before = result.getHistogramEntries() == null ? 0 : result.getHistogramEntries().size();
            if (hp.entries().size() > before) {
                result.setHistogramEntries(hp.entries());
                if (hp.totalClasses() > 0) result.setTotalHistogramClasses(hp.totalClasses());
                logger.info("[Histogram] 확장 완료 {}행 (이전 {}행, 총 {} 클래스) {}ms — {}",
                        hp.entries().size(), before, result.getTotalHistogramClasses(),
                        System.currentTimeMillis() - t0, result.getFilename());
            } else {
                logger.warn("[Histogram] 확장 결과가 더 작음({} <= {}) — Overview 행 유지: {}",
                        hp.entries().size(), before, result.getFilename());
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            logger.info("[Histogram] 취소 감지 — 확장 쿼리 중단: {}", result.getFilename());
        } catch (Exception e) {
            logger.warn("[Histogram] 확장 쿼리 실패 — Overview 행 유지: {} ({})", result.getFilename(), msgOf(e));
        } finally {
            try { deleteDirectoryRecursively(qdir); }
            catch (Exception ce) { logger.debug("[Histogram] 작업 디렉토리 정리 실패: {}", msgOf(ce)); }
        }
    }

    /** system_properties `_Query.zip` 의 index.html 2열 표를 (key → value) 맵으로 파싱. 입력 순서 보존. */
    private java.util.Map<String, String> parseSystemPropertiesZip(File zip) {
        java.util.Map<String, String> map = new java.util.LinkedHashMap<>();
        forEachQueryZipRow(zip, "[SysProp] Failed to parse system properties zip: {}", cells -> {
            // MAT system_properties 출력: 3열 [Collection | Key | Value] 플랫 테이블.
            // 헤더행: [Collection, Key, Value], 데이터행: [java.util.Properties@0x..., key, value],
            // 푸터행: [Total: N entries, "", ""]
            // 2열 폴백도 허용 (MAT 버전에 따라 가능).
            String key, value;
            if (cells.size() >= 3) { key = cells.get(1); value = cells.get(2); }
            else if (cells.size() == 2) { key = cells.get(0); value = cells.get(1); }
            else return;
            // 헤더("Key"/"Collection")·푸터("Total:")·빈 키 제외
            if (key.isEmpty() || key.equalsIgnoreCase("Key") || key.equalsIgnoreCase("Name")
                    || key.equalsIgnoreCase("Collection")
                    || key.toLowerCase().startsWith("total")) return;
            map.put(key, value);
        });
        return map;
    }

    /**
     * MAT HTML 새니타이즈 — OWASP whitelist 기반.
     * 이전 버전에서 전체 HTML 문서가 저장된 경우 body 추출 후 정제.
     */
    private String extractBodyContent(String html) {
        if (html == null || html.isEmpty()) return html;
        return com.heapdump.analyzer.util.HtmlSanitizer.sanitize(html);
    }

    private void cleanupTmpDir() {
        File tmpDir = tmpDirectory();
        if (!tmpDir.exists()) return;
        File[] files = tmpDir.listFiles();
        if (files == null || files.length == 0) return;
        int cleaned = 0;
        for (File f : files) {
            if (f.isFile() && f.delete()) cleaned++;
        }
        if (cleaned > 0) {
            logger.info("[Cleanup] Removed {} leftover tmp files", cleaned);
        }
    }

    @PreDestroy
    public void shutdown() {
        logger.info("[Shutdown] HeapDumpAnalyzerService shutting down — saved results: {}, terminating thread pool...",
                resultCache.size());
        // S4-006: 살아 있는 MAT 를 자식까지 먼저 정리한다 — 스레드 인터럽트로 finally 가 돌기 전에 JVM 이 끝나면
        // MAT 본체(-Xmx2048m)가 고아로 남고, restart.sh 는 JAR 이름으로만 프로세스를 찾아 이것을 지우지 못한다.
        for (Process p : new ArrayList<>(liveMatProcesses)) {
            if (p.isAlive()) {
                long kids = killMatProcessTree(p, "shutdown");
                logger.warn("[Shutdown] 실행 중인 MAT 프로세스 트리 종료 (pid={}, 자식={}개)", safePid(p), kids);
            }
        }
        executor.shutdownNow();
        try {
            if (executor.awaitTermination(5, TimeUnit.SECONDS)) {
                logger.info("[Shutdown] Thread pool terminated gracefully");
            } else {
                logger.warn("[Shutdown] Thread pool did not terminate within 5 seconds");
            }
        } catch (InterruptedException e) {
            logger.warn("[Shutdown] Thread pool termination interrupted");
            Thread.currentThread().interrupt();
        }
        cleanupTmpDir();
        logger.info("[Shutdown] HeapDumpAnalyzerService shutdown complete");
    }

    // ── 설정 Getter/Setter ───────────────────────────────────────

    public boolean isKeepUnreachableObjects()      { return keepUnreachableObjects; }
    public boolean setKeepUnreachableObjects(boolean v) {
        this.keepUnreachableObjects = v;
        logger.info("keep_unreachable_objects set to {}", v);
        return persistSettings();
    }

    public boolean isCompressAfterAnalysis()      { return compressAfterAnalysis; }
    public boolean setCompressAfterAnalysis(boolean v) {
        this.compressAfterAnalysis = v;
        logger.info("compress_after_analysis set to {}", v);
        return persistSettings();
    }

    public boolean isDominatorRefsEnabled()       { return dominatorRefsEnabled; }
    public boolean setDominatorRefsEnabled(boolean v) {
        this.dominatorRefsEnabled = v;
        logger.info("mat.dominator-refs.enabled set to {}", v);
        return persistSettings();
    }

    public boolean isAllowAllExtensions()         { return allowAllExtensions; }
    public boolean setAllowAllExtensions(boolean v) {
        this.allowAllExtensions = v;
        com.heapdump.analyzer.util.FilenameValidator.setAllowAllExtensions(v);
        logger.info("allow_all_extensions set to {}", v);
        return persistSettings();
    }

    public int  getSessionTimeoutMinutes()        { return sessionTimeoutMinutes; }
    public boolean setSessionTimeoutMinutes(int minutes) {
        this.sessionTimeoutMinutes = com.heapdump.analyzer.config.SessionTimeoutPolicy.validate(minutes);
        logger.info("session_timeout_minutes set to {}", minutes);
        return persistSettings();
    }

    public int  getDashboardDetectDays()          { return dashboardDetectDays; }
    public boolean setDashboardDetectDays(int days) {
        if (days < 7 || days > 90) throw new IllegalArgumentException("대시보드 탐지 기간은 7~90일 사이여야 합니다.");
        this.dashboardDetectDays = days;
        logger.info("dashboard_detect_days set to {}", days);
        return persistSettings();
    }

    /** 화면 자동 갱신 주기 허용값(초). 설정 화면의 선택지와 1:1 — 값을 늘리면 settings.html 의 option 도 함께. */
    static final int[] UI_REFRESH_ALLOWED = {10, 30, 60};
    static boolean isUiRefreshAllowed(int sec) {
        for (int a : UI_REFRESH_ALLOWED) if (a == sec) return true;
        return false;
    }

    /** 대시보드 Recent Files 표시 개수 허용값. 설정 화면의 선택지와 1:1 — 값을 늘리면 settings.html 의 option 도 함께. */
    static final int[] RECENT_FILES_ALLOWED = {5, 10, 15, 20};
    static boolean isRecentFilesAllowed(int n) {
        for (int a : RECENT_FILES_ALLOWED) if (a == n) return true;
        return false;
    }

    /** 대시보드에 그릴 개수 — application.properties 에 허용값 밖의 값이 손으로 들어와 있어도 1~20 안에서만 쓴다. */
    public int getDashboardHistoryMaxDisplay() {
        int n = config.getDashboardHistoryMaxDisplay();
        return n < 1 ? 5 : Math.min(n, 20);
    }
    public boolean setDashboardHistoryMaxDisplay(int n) {
        if (!isRecentFilesAllowed(n)) throw new IllegalArgumentException("Recent Files 표시 개수는 5·10·15·20 중 하나여야 합니다.");
        config.setDashboardHistoryMaxDisplay(n);
        logger.info("dashboard_history_max_display set to {}", n);
        return persistSettings();
    }

    public int  getUiRefreshIntervalSec()      { return config.getUiRefreshIntervalSec(); }
    public boolean setUiRefreshIntervalSec(int sec) {
        if (!isUiRefreshAllowed(sec)) throw new IllegalArgumentException("화면 갱신 주기는 10·30·60초 중 하나여야 합니다.");
        config.setUiRefreshIntervalSec(sec);
        logger.info("ui_refresh_interval_sec set to {}", sec);
        return persistSettings();
    }

    public long getMaxUploadSizeBytes()           { return maxUploadSizeBytes; }
    public boolean setMaxUploadSizeBytes(long bytes) {
        if (bytes <= 0) {
            throw new IllegalArgumentException("업로드 크기는 0보다 커야 합니다.");
        }
        if (bytes > MAX_UPLOAD_LIMIT_BYTES) {
            throw new IllegalArgumentException("업로드 크기는 최대 50 GB를 초과할 수 없습니다.");
        }
        this.maxUploadSizeBytes = bytes;
        logger.info("max_upload_size_bytes set to {} ({} GB)", bytes, bytes / (1024.0 * 1024 * 1024));
        return persistSettings();
    }

    /** Dominator Refs 사전계산 시간 예산 허용 범위(초). 60초 미만은 사실상 무의미, 30분 초과는 MAT 장기 점유. */
    static final long DOM_PRECOMPUTE_BUDGET_MIN = 60L;
    static final long DOM_PRECOMPUTE_BUDGET_MAX = 1800L;

    /**
     * 사전계산 시간 예산(초) 변경. 예산을 넘기면 거기까지만 저장하고 나머지는 클릭 시 lazy 조회된다.
     * 항목당 MAT 쿼리 2회(약 6초)이므로 top-n 30 전량에는 190초 이상이 필요하다.
     * 다음 분석부터 적용(진행 중인 사전계산에는 영향 없음).
     */
    public boolean setDominatorRefsPrecomputeBudgetSeconds(long seconds) {
        if (seconds < DOM_PRECOMPUTE_BUDGET_MIN || seconds > DOM_PRECOMPUTE_BUDGET_MAX) {
            throw new IllegalArgumentException(
                    "사전계산 시간 예산은 " + DOM_PRECOMPUTE_BUDGET_MIN + "~" + DOM_PRECOMPUTE_BUDGET_MAX + "초 범위여야 합니다.");
        }
        config.setDominatorRefsPrecomputeBudgetSeconds(seconds);
        logger.info("[Settings] dominator-refs precompute budget set to {}s", seconds);
        return persistSettings();
    }

    // ── 로그인 2차인증 설정 facade (TwoFactorConfigService 위임 + 영속화) ──

    public boolean setTwoFactorMode(String mode) {
        twoFactorConfig.setTwoFactorMode(mode);
        return persistSettings();
    }

    public boolean setTwoFactorAdminPolicy(String policy) {
        twoFactorConfig.setTwoFactorAdminPolicy(policy);
        return persistSettings();
    }

    public boolean setSsoConfig(String endpointUrl, String clientId, String clientSecret, String redirectUri) {
        twoFactorConfig.setSsoConfig(endpointUrl, clientId, clientSecret, redirectUri);
        return persistSettings();
    }

    // ── 비밀번호 만료 정책 facade (PasswordPolicyConfigService 위임 + 영속화) ──

    public boolean setPasswordPolicy(int expiryDays, boolean adminExempt) {
        passwordPolicyConfig.setPasswordPolicy(expiryDays, adminExempt);
        return persistSettings();
    }

    // ── 비밀번호 반복 실패 잠금 정책 facade (AccountLockPolicyConfigService 위임 + 영속화) ──

    public boolean setAccountLockPolicy(boolean enabled, int threshold, boolean adminExempt) {
        accountLockPolicyConfig.setAccountLockPolicy(enabled, threshold, adminExempt);
        return persistSettings();
    }

    // ── 클라이언트 IP 프록시 사용 facade (ClientIpConfigService 위임 + 영속화, v2.7.13) ──

    /** 호출 전에 {@link ClientIpConfigService#validate} 를 통과해야 한다. */
    public boolean setProxyIpPolicy(boolean enabled, String addresses) {
        clientIpConfig.setPolicy(enabled, addresses);
        return persistSettings();
    }

    // ── 동시 로그인 제한 facade (ConcurrentLoginConfigService 위임 + 영속화, 2026-12-14 S2-006 후속) ──

    public boolean setConcurrentLoginLimit(boolean enabled) {
        concurrentLoginConfig.setEnabled(enabled);
        return persistSettings();
    }

    // ── 런타임 설정 영속화 (settings.json) ─────────────────────────

    /**
     * 외부 서비스(예: RemoteDumpService 의 SSH local user/SCP temp dir/scan interval 변경)가
     * 런타임 설정을 바꾼 뒤 settings.json + application.properties 동기화를 트리거하기 위한 공개 진입점.
     */
    public boolean persistRuntimeSettings() {
        return persistSettings();
    }

    private File getSettingsFile() {
        return new File(config.getDataDirectory(), SETTINGS_FILE);
    }

    private void loadPersistedSettings() {
        File file = getSettingsFile();

        // 1) 파일이 없으면 기본값으로 새로 생성
        if (!file.exists()) {
            logger.info("[Settings] No persisted settings file found — creating with application.properties defaults");
            persistSettings();
            return;
        }

        // 2) 읽기 — 비었거나 깨졌으면 마지막 저장본(settings.json.bak)으로 되돌리고, 그것도 없을 때만 기본값
        //    ⚠️ 복원 단계(5)를 이 판정에 섞지 말 것. 예전엔 한 try 로 묶여 있어
        //    AES 복호화 실패 같은 복원 예외가 "깨진 JSON" 으로 오인됐고,
        //    settings.json 을 .corrupted 로 밀어낸 뒤 LLM/RAG/2FA/비밀번호정책/원격
        //    설정 전량을 기본값으로 리셋했다(함정 25).
        Map<String, Object> parsed = SettingsFile.read(file.toPath(), objectMapper);
        if (parsed == null) parsed = SettingsFile.recover(file, objectMapper);
        if (parsed == null && !Files.isReadable(file.toPath())) {
            // 깨진 게 아니라 권한 문제다 — 기본값으로 덮어쓰면 멀쩡한 설정을 잃는다
            logger.error("[Settings] settings.json 을 읽을 권한이 없어 기본값으로 기동합니다(파일은 그대로 둠): {}", file.getAbsolutePath());
            return;
        }
        if (parsed == null) {
            logger.error("[Settings] 되돌릴 저장본이 없어 application.properties 기본값으로 다시 만듭니다 — 2차 인증·계정 잠금·비밀번호 만료 설정을 확인하세요");
            persistSettings();
            return;
        }
        final Map<String, Object> saved = parsed;

        // 5) 개별 설정 복원 — 그룹별 격리. 한 그룹이 실패해도 나머지는 복원되며
        //    settings.json 은 절대 삭제/리셋하지 않는다.
        List<String> failed = new ArrayList<>();
        applyStep(failed, "scalar",         () -> restoreScalarSettings(saved));
        applyStep(failed, "llm",            () -> llmConfig.applyFromSettings(saved));
        applyStep(failed, "llmRateLimit",   () -> llmRateLimitService.applyFromSettings(saved));
        applyStep(failed, "rag",            () -> ragConfig.applyFromSettings(saved));
        applyStep(failed, "twoFactor",      () -> twoFactorConfig.applyFromSettings(saved));
        applyStep(failed, "passwordPolicy", () -> passwordPolicyConfig.applyFromSettings(saved));
        applyStep(failed, "accountLock",    () -> accountLockPolicyConfig.applyFromSettings(saved));
        applyStep(failed, "clientIp",       () -> clientIpConfig.applyFromSettings(saved));
        applyStep(failed, "concurrentLogin",() -> concurrentLoginConfig.applyFromSettings(saved));
        applyStep(failed, "llmGuard",       () -> llmGuard.applyFromSettings(saved));
        applyStep(failed, "promptSecurity", () -> promptSecurity.applyFromSettings(saved));
        applyStep(failed, "remote",         () -> remoteDumpService.applyFromSettings(saved));

        if (ragConfig.isRagEnabled()) {
            logger.info("[Settings] RAG enabled: url={}, index={}, mode={}",
                    ragConfig.getRagElasticsearchUrl(), ragConfig.getRagIndex(), ragConfig.getRagSearchMode());
        }
        // 환경변수 LLM_API_KEY 우선 + 로깅은 LlmConfigService 에서 처리
        applyStep(failed, "llmEnvOverride", () -> llmConfig.applyEnvOverride());
        if (llmConfig.isLlmEnabled()) {
            logger.info("[Settings] LLM enabled: provider={}, model={}",
                    llmConfig.getLlmProvider(), llmConfig.getLlmModel());
        }

        logger.info("[Settings] Persisted settings loaded from {}", file.getAbsolutePath());

        // 6) application.properties 동기화 — 복원이 완전할 때만.
        //    반쪽 상태를 properties 로 내보내면 2차 오염이 된다.
        SettingsFile.ensureBackup(file);
        if (failed.isEmpty()) {
            // 레거시 평문 LLM API 키는 여기서 1회 ENC(...) 로 봉인한다.
            // persistSettings() 가 syncApplicationProperties() 까지 수행하므로 중복 호출하지 않는다.
            if (llmConfig.isLlmApiKeyUnsealed() || promptSecurity.isAppIdUnsealed()) {
                logger.warn("[Settings] 평문 시크릿(LLM API 키 / Prompt Security APP-ID) 감지 — settings.json/application.properties 재봉인 수행");
                persistSettings();
            } else if (com.heapdump.analyzer.util.AesEncryptor.previousKeyDecryptCount() > 0) {
                // 이전 키(내장 기본 키 등)로 풀린 시크릿이 있다 — SecretValue.forStorage 가 현재 키로 다시 봉인한다(보안 조치 H6)
                logger.warn("[Secret] 이전 암호화 키로 풀린 값 감지 — settings.json/application.properties 를 현재 키로 다시 봉인");
                persistSettings();
            } else {
                syncApplicationProperties();
            }
        } else {
            logger.error("[Settings] 복원 실패 그룹 {} — application.properties 동기화 생략 (기존 값 보존)", failed);
        }
    }

    /**
     * 복원 단계 1개 실행. 실패해도 예외를 전파하지 않고 실패 그룹명만 수집한다.
     * (테스트에서 직접 호출하므로 package-private)
     */
    static void applyStep(List<String> failed, String name, Runnable step) {
        try {
            step.run();
        } catch (Exception e) {
            failed.add(name);
            logger.error("[Settings] 설정 복원 실패 (group={}) — {}: {} (settings.json 은 보존)",
                    name, e.getClass().getSimpleName(), e.getMessage(), e);
        }
    }

    /** 스칼라 설정 복원 (LLM/RAG/2FA/비밀번호정책/원격 제외, 타입 안전 처리). */
    @SuppressWarnings("unchecked")
    private void restoreScalarSettings(Map<String, Object> saved) {
        restoreBool(saved, "keepUnreachableObjects", v -> this.keepUnreachableObjects = v);
        restoreBool(saved, "compressAfterAnalysis",  v -> this.compressAfterAnalysis = v);
        restoreBool(saved, "dominatorRefsEnabled",   v -> this.dominatorRefsEnabled = v);
        restoreBool(saved, "allowAllExtensions",     v -> this.allowAllExtensions = v);
        // FilenameValidator 정적 플래그 동기화 — 컨트롤러 입구 검증이 토글을 인식하도록.
        com.heapdump.analyzer.util.FilenameValidator.setAllowAllExtensions(this.allowAllExtensions);

        if (saved.containsKey("maxUploadSizeBytes")) {
            Object val = saved.get("maxUploadSizeBytes");
            long bytes = 0;
            if (val instanceof Number) {
                bytes = ((Number) val).longValue();
            } else if (val != null) {
                try { bytes = Long.parseLong(String.valueOf(val)); }
                catch (NumberFormatException e) { logger.warn("[Settings] maxUploadSizeBytes 값이 숫자가 아님 — 기존 값 유지: {}", val); }
            }
            if (bytes > 0 && bytes <= MAX_UPLOAD_LIMIT_BYTES) {
                this.maxUploadSizeBytes = bytes;
                logger.info("[Settings] Restored maxUploadSizeBytes={} ({} GB)",
                        bytes, bytes / (1024.0 * 1024 * 1024));
            } else {
                logger.warn("[Settings] Invalid maxUploadSizeBytes={}, using default {} GB",
                        val, DEFAULT_UPLOAD_SIZE_BYTES / (1024 * 1024 * 1024));
            }
        }

        if (saved.containsKey("dominatorRefsPrecomputeBudgetSeconds")) {
            Object val = saved.get("dominatorRefsPrecomputeBudgetSeconds");
            long sec = 0;
            if (val instanceof Number) {
                sec = ((Number) val).longValue();
            } else if (val != null) {
                try { sec = Long.parseLong(String.valueOf(val)); }
                catch (NumberFormatException e) { logger.warn("[Settings] dominatorRefsPrecomputeBudgetSeconds 값이 숫자가 아님 — 기존 값 유지: {}", val); }
            }
            if (sec >= DOM_PRECOMPUTE_BUDGET_MIN && sec <= DOM_PRECOMPUTE_BUDGET_MAX) {
                config.setDominatorRefsPrecomputeBudgetSeconds(sec);
                logger.info("[Settings] Restored dominatorRefsPrecomputeBudgetSeconds={}", sec);
            } else {
                logger.warn("[Settings] Invalid dominatorRefsPrecomputeBudgetSeconds={}, keeping {}",
                        val, config.getDominatorRefsPrecomputeBudgetSeconds());
            }
        }

        // 새 키(분)가 없으면 옛 키 sessionTimeoutHours(1~6) × 60 — 운영의 3시간 설정이 180분으로 이어진다
        Integer restoredTimeout = com.heapdump.analyzer.config.SessionTimeoutPolicy.restoreMinutes(saved);
        if (restoredTimeout != null) {
            this.sessionTimeoutMinutes = restoredTimeout;
            logger.info("[Settings] Restored sessionTimeoutMinutes={}", restoredTimeout);
        } else if (saved.containsKey(com.heapdump.analyzer.config.SessionTimeoutPolicy.SETTINGS_KEY)
                || saved.containsKey(com.heapdump.analyzer.config.SessionTimeoutPolicy.LEGACY_HOURS_KEY)) {
            logger.warn("[Settings] Invalid session timeout in settings.json, keeping {}m", sessionTimeoutMinutes);
        }

        if (saved.containsKey("dashboardDetectDays")) {
            Object val = saved.get("dashboardDetectDays");
            int d = (val instanceof Number) ? ((Number) val).intValue() : 14;
            int[] allowed = {7, 14, 30, 60, 90};
            boolean valid = false;
            for (int a : allowed) if (a == d) { valid = true; break; }
            if (valid) {
                this.dashboardDetectDays = d;
                logger.info("[Settings] Restored dashboardDetectDays={}", d);
            }
        }

        if (saved.containsKey("dashboardHistoryMaxDisplay")) {
            Object val = saved.get("dashboardHistoryMaxDisplay");
            int n = -1;
            if (val instanceof Number) n = ((Number) val).intValue();
            else if (val != null) {
                try { n = Integer.parseInt(String.valueOf(val).trim()); }
                catch (NumberFormatException e) { logger.warn("[Settings] dashboardHistoryMaxDisplay 값이 숫자가 아님({}) — 현재값 유지", val); }
            }
            if (isRecentFilesAllowed(n)) {
                config.setDashboardHistoryMaxDisplay(n);
                logger.info("[Settings] Restored dashboardHistoryMaxDisplay={}", n);
            } else if (n != -1) {
                logger.warn("[Settings] dashboardHistoryMaxDisplay={} 는 허용값(5/10/15/20)이 아님 — 현재값 {} 유지", n, config.getDashboardHistoryMaxDisplay());
            }
        }

        if (saved.containsKey("uiRefreshIntervalSec")) {
            Object val = saved.get("uiRefreshIntervalSec");
            int sec = -1;
            if (val instanceof Number) sec = ((Number) val).intValue();
            else if (val != null) {
                try { sec = Integer.parseInt(String.valueOf(val).trim()); }
                catch (NumberFormatException e) { logger.warn("[Settings] uiRefreshIntervalSec 값이 숫자가 아님({}) — 현재값 유지", val); }
            }
            if (isUiRefreshAllowed(sec)) {
                config.setUiRefreshIntervalSec(sec);
                logger.info("[Settings] Restored uiRefreshIntervalSec={}", sec);
            } else if (sec != -1) {
                logger.warn("[Settings] uiRefreshIntervalSec={} 는 허용값(10/30/60)이 아님 — 현재값 {} 유지", sec, config.getUiRefreshIntervalSec());
            }
        }
    }

    /** boolean 스칼라 복원 — Boolean 외 타입("true"/"false" 문자열 등)은 parseBoolean 폴백 + WARN. */
    private void restoreBool(Map<String, Object> saved, String key, java.util.function.Consumer<Boolean> apply) {
        if (!saved.containsKey(key)) return;
        Object val = saved.get(key);
        boolean b;
        if (val instanceof Boolean) {
            b = (Boolean) val;
        } else {
            b = Boolean.parseBoolean(String.valueOf(val));
            logger.warn("[Settings] {} had unexpected type '{}', parsed as {}",
                    key, val == null ? "null" : val.getClass().getSimpleName(), b);
        }
        apply.accept(b);
        logger.info("[Settings] Restored {}={}", key, b);
    }

    /**
     * 런타임 설정을 settings.json 에 기록하고 application.properties 를 동기화한다.
     *
     * <p>⚠ <b>실패해도 예외를 던지지 않는다</b> — 기동 경로(loadPersistedSettings 의 레거시 봉인·
     * 손상 복구)에서도 호출되기 때문에 여기서 던지면 앱이 뜨지 않는다. 대신 성공 여부를 돌려주어
     * 호출자가 "메모리에는 반영됐지만 재기동하면 사라진다"는 사실을 사용자에게 알릴 수 있게 한다
     * (2026-09-02 — 종전에는 IOException 을 삼켜 화면에 '저장 완료'가 떴다).
     * 화면에서 부르는 setter 는 이 값을 그대로 돌려주고, 컨트롤러가 {@code PersistOutcome} 으로 응답에 싣는다(S6-003).
     *
     * @return settings.json 에 실제로 기록됐으면 true
     */
    private boolean persistSettings() {
        // 값을 모으는 것부터 쓰기까지 한 번에 하나만 — 동시에 저장하면 먼저 모은 옛 값이 나중에 쓰일 수 있다
        synchronized (settingsLock) {
            return persistSettingsLocked();
        }
    }

    private boolean persistSettingsLocked() {
        File file = getSettingsFile();
        boolean persisted = false;
        try {
            // data 디렉토리가 없으면 생성
            File parentDir = file.getParentFile();
            if (parentDir != null && !parentDir.exists()) {
                if (parentDir.mkdirs()) {
                    logger.info("[Settings] Created data directory: {}", parentDir.getAbsolutePath());
                } else {
                    logger.error("[Settings] Failed to create data directory: {}", parentDir.getAbsolutePath());
                    return false;
                }
            }

            Map<String, Object> settings = new LinkedHashMap<>();
            settings.put("keepUnreachableObjects", keepUnreachableObjects);
            settings.put("compressAfterAnalysis", compressAfterAnalysis);
            settings.put("dominatorRefsEnabled", dominatorRefsEnabled);
            settings.put("dominatorRefsPrecomputeBudgetSeconds", config.getDominatorRefsPrecomputeBudgetSeconds());
            settings.put("maxUploadSizeBytes", maxUploadSizeBytes);
            settings.put("allowAllExtensions", allowAllExtensions);
            settings.put(com.heapdump.analyzer.config.SessionTimeoutPolicy.SETTINGS_KEY, sessionTimeoutMinutes);
            settings.put("dashboardDetectDays", dashboardDetectDays);
            settings.put("uiRefreshIntervalSec", config.getUiRefreshIntervalSec());
            settings.put("dashboardHistoryMaxDisplay", config.getDashboardHistoryMaxDisplay());
            // LLM/RAG/2FA/원격 설정 — 각 서비스에 위임
            llmConfig.collectSettings(settings);
            llmRateLimitService.collectSettings(settings);
            ragConfig.collectSettings(settings);
            twoFactorConfig.collectSettings(settings);
            passwordPolicyConfig.collectSettings(settings);
            accountLockPolicyConfig.collectSettings(settings);
            clientIpConfig.collectSettings(settings);
            concurrentLoginConfig.collectSettings(settings);
            llmGuard.collectSettings(settings);
            promptSecurity.collectSettings(settings);
            remoteDumpService.collectSettings(settings);
            SettingsFile.write(file, settings, objectMapper);
            persisted = true;
            logger.info("[Settings] Persisted settings to {}", file.getAbsolutePath());
        } catch (IOException | tools.jackson.core.JacksonException e) {
            // 이 메서드는 기동 경로에서도 불리므로 던지지 않고 persisted=false 로만 알린다.
            logger.error("[Settings] settings.json 저장 실패 — 메모리에만 적용됨, 재기동하면 이전 값으로 돌아감: {}", e.toString());
        }

        // application.properties도 동기화
        syncApplicationProperties();
        return persisted;
    }

    /**
     * application.properties 파일의 런타임 변경 가능 설정값을 현재 값으로 동기화.
     * 줄 단위 치환으로 주석/포맷을 보존한다.
     */
    private void syncApplicationProperties() {
        File propsFile = findExternalPropertiesFile();
        if (propsFile == null) {
            logger.debug("[Settings] External application.properties not found, skip sync");
            return;
        }

        try {
            Map<String, String> updates = new LinkedHashMap<>();
            updates.put("mat.keep.unreachable.objects", String.valueOf(keepUnreachableObjects));
            updates.put("analysis.compress-after-analysis", String.valueOf(compressAfterAnalysis));
            updates.put("mat.dominator-refs.enabled", String.valueOf(dominatorRefsEnabled));
            updates.put("mat.dominator-refs.precompute.budget-seconds",
                    String.valueOf(config.getDominatorRefsPrecomputeBudgetSeconds()));
            updates.put("ui.refresh.interval-sec", String.valueOf(config.getUiRefreshIntervalSec()));
            updates.put("dashboard.history.max-display", String.valueOf(config.getDashboardHistoryMaxDisplay()));
            String multipartSize = formatBytesAsSpringSize(maxUploadSizeBytes);
            updates.put("spring.servlet.multipart.max-file-size", multipartSize);
            updates.put("spring.servlet.multipart.max-request-size", multipartSize);
            updates.put("server.servlet.session.timeout",
                    com.heapdump.analyzer.config.SessionTimeoutPolicy.toPropertyValue(sessionTimeoutMinutes));
            // LLM/RAG/2FA/원격 설정 — 각 서비스에 위임
            llmConfig.collectApplicationProperties(updates);
            llmRateLimitService.collectApplicationProperties(updates);
            ragConfig.collectApplicationProperties(updates);
            twoFactorConfig.collectApplicationProperties(updates);
            passwordPolicyConfig.collectApplicationProperties(updates);
            accountLockPolicyConfig.collectApplicationProperties(updates);
            clientIpConfig.collectApplicationProperties(updates);
            concurrentLoginConfig.collectApplicationProperties(updates);
            llmGuard.collectApplicationProperties(updates);
            promptSecurity.collectApplicationProperties(updates);
            remoteDumpService.collectApplicationProperties(updates);
            // 값은 properties 형식으로 이스케이프한다 — 줄바꿈이 든 관리자 설정값이 새 속성 줄을 만들지 못하게(보안 조치 S1-009)
            com.heapdump.analyzer.util.PropertiesLines.updateFile(propsFile.toPath(), updates);
            logger.info("[Settings] application.properties 동기화 완료: {}", propsFile.getAbsolutePath());
        } catch (IOException e) {
            logger.warn("[Settings] application.properties 동기화 실패: {}", e.getMessage());
        }
    }

    /**
     * bytes 를 Spring DataSize 표기 (예: 5GB / 512MB / 1024KB) 로 변환.
     * 정확히 GB/MB/KB 단위로 떨어지면 해당 단위, 아니면 byte 값을 그대로 반환.
     */
    private static String formatBytesAsSpringSize(long bytes) {
        long gb = 1024L * 1024 * 1024;
        long mb = 1024L * 1024;
        long kb = 1024L;
        if (bytes % gb == 0) return (bytes / gb) + "GB";
        if (bytes % mb == 0) return (bytes / mb) + "MB";
        if (bytes % kb == 0) return (bytes / kb) + "KB";
        return String.valueOf(bytes) + "B";
    }

    private File findExternalPropertiesFile() {
        // 1) JAR과 같은 디렉토리
        // Spring Boot 3.x 팻 JAR은 getCodeSource().getLocation()이 nested:/...!/... 또는
        // jar:file:/...!/... 형태라 toURI()->new File() 변환이 실패함.
        // URL 문자열에서 .jar 경로를 직접 추출하여 처리.
        try {
            String loc = getClass().getProtectionDomain().getCodeSource().getLocation().toString();
            // "nested:/path/to/app.jar/!BOOT-INF/..." 또는 "jar:file:/path/to/app.jar!/..."
            String jarPath = loc;
            if (jarPath.contains(".jar!") || jarPath.contains(".jar/!")) {
                int idx = jarPath.contains(".jar!") ? jarPath.indexOf(".jar!") : jarPath.indexOf(".jar/!");
                jarPath = jarPath.substring(0, idx + 4); // ".jar" 까지만
            }
            // 스킴 제거 (nested:, jar:file:, file: 등)
            jarPath = jarPath.replaceFirst("^(?:nested:|jar:file:|file:)", "");
            File jarDir = new File(jarPath).getParentFile();
            if (jarDir != null) {
                File f = new File(jarDir, "application.properties");
                if (f.exists()) return f;
            }
        } catch (Exception e) {
            logger.debug("[Settings] JAR 위치 기준 application.properties 탐색 실패: {}", e.toString());
        }

        // 2) 현재 작업 디렉토리
        try {
            File f = new File(System.getProperty("user.dir", "."), "application.properties");
            if (f.exists()) return f;
        } catch (Exception e) {
            logger.debug("[Settings] 작업 디렉토리 기준 application.properties 탐색 실패: {}", e.toString());
        }

        // 3) 프로젝트 소스 디렉토리 (개발 환경)
        File srcProps = new File("src/main/resources/application.properties");
        if (srcProps.exists()) return srcProps;

        return null;
    }
    public File findExternalPropertiesFilePublic() { return findExternalPropertiesFile(); }
    public String  getHeapDumpDirectory()          { return config.getHeapDumpDirectory(); }
    public String  getMatCliPath()                 { return config.getMatCliPath(); }
    public int     getCachedResultCount()          { return resultCache.size(); }
    public Collection<HeapAnalysisResult> getAllCachedResults() { return resultCache.values(); }
    public Set<String> getCacheKeys()               { return resultCache.keys(); }
    public boolean isMatCliReady()                 { return config.isMatCliReady(); }
    public String  getMatCliStatusMessage()        { return config.getMatCliStatusMessage(); }

    // ── LLM 설정 setter — LlmConfigService 위임 + persistSettings 부수효과.
    //    getter 는 2026-08-02 제거: 소비처가 LlmConfigService/RagConfigService 직접 주입.
    public boolean setLlmEnabled(boolean enabled) {
        llmConfig.setLlmEnabled(enabled);
        return persistSettings();
    }

    public boolean setLlmConfig(String provider, String apiUrl, String model,
                             int maxInputTokens, int maxOutputTokens, String newApiKey) {
        llmConfig.setLlmConfig(provider, apiUrl, model, maxInputTokens, maxOutputTokens, newApiKey);
        return persistSettings();
    }

    public boolean setLlmApiKey(String apiKey) {
        llmConfig.setLlmApiKey(apiKey);
        return persistSettings();
    }

    public boolean setLlmChatSystemPrompt(String prompt) {
        llmConfig.setLlmChatSystemPrompt(prompt);
        return persistSettings();
    }

    public boolean setLlmChatRestoreIncludeHistory(boolean v) {
        llmConfig.setLlmChatRestoreIncludeHistory(v);
        return persistSettings();
    }

    public boolean setLlmSslVerify(boolean sslVerify) {
        llmConfig.setLlmSslVerify(sslVerify);
        return persistSettings();
    }

    /**
     * AI 입·출력 민감정보 탐지 토글 — LlmGuardService 위임 + persistSettings 부수효과.
     * @return settings.json 기록 성공 여부
     */
    public boolean setLlmGuardSettings(boolean inputCheck, boolean outputMask, boolean outputInstruction) {
        llmGuard.setSettings(inputCheck, outputMask, outputInstruction);
        return persistSettings();
    }

    /**
     * 사내 Prompt Security 연동 설정 — 검증·적용은 PromptSecurityService, 영속화는 여기(함정 40).
     * @return settings.json 기록 성공 여부
     * @throws IllegalArgumentException 검증 실패(적용하지 않는다)
     */
    public boolean setPromptSecuritySettings(
            com.heapdump.analyzer.service.promptsecurity.PromptSecurityService.Settings s) {
        promptSecurity.apply(s);
        return persistSettings();
    }

    /** LLM 호출량 제한 — LlmRateLimitService 위임 + persistSettings 부수효과. */
    public boolean setLlmRateLimit(boolean enabled, int perSecond, int perMinute, int perDay, int concurrent) {
        llmRateLimitService.setLlmRateLimit(enabled, perSecond, perMinute, perDay, concurrent);
        return persistSettings();
    }

    // ── RAG 설정 setter — RagConfigService 위임 + persistSettings 부수효과.
    //    getter 는 2026-08-02 제거: 소비처가 RagConfigService 직접 주입.
    /** @return settings.json 기록 성공 여부 — false 면 재기동 시 이전 값으로 돌아간다. */
    public boolean setRagEnabled(boolean enabled) {
        ragConfig.setRagEnabled(enabled);
        return persistSettings();
    }

    public boolean setRagConfig(String url, String authType, String username,
                             String password, String apiKey, String index, boolean sslVerify,
                             String searchMode, String textField, int topK, double minScore,
                             int timeoutSeconds) {
        ragConfig.setRagConfig(url, authType, username, password, apiKey, index, sslVerify,
                searchMode, textField, topK, minScore, timeoutSeconds);
        return persistSettings();
    }

    public boolean setRagSemanticConfig(String queryType, String modelId, String tokensField, String semanticField) {
        ragConfig.setRagSemanticConfig(queryType, modelId, tokensField, semanticField);
        return persistSettings();
    }

    public boolean setRagEmbeddingConfig(String provider, String apiUrl, String apiKey, String model,
                                      int dimension, int timeoutSeconds, String vectorField, int numCandidates) {
        ragConfig.setRagEmbeddingConfig(provider, apiUrl, apiKey, model, dimension, timeoutSeconds, vectorField, numCandidates);
        return persistSettings();
    }

    public boolean setRagChromaConfig(String url, String apiPath, String tenant, String database,
                                   String collection, String authType, String token,
                                   String space, int timeoutSeconds, boolean sslVerify) {
        ragConfig.setRagChromaConfig(url, apiPath, tenant, database, collection,
                authType, token, space, timeoutSeconds, sslVerify);
        return persistSettings();
    }

    public boolean setRagChunkingConfig(boolean enabled, String strategy, int size, int overlap,
                                     int maxChunksPerDoc, int maxTotalChars) {
        ragConfig.setRagChunkingConfig(enabled, strategy, size, overlap, maxChunksPerDoc, maxTotalChars);
        return persistSettings();
    }

    public boolean setLlmFileAttachEnabled(boolean v) {
        llmConfig.setLlmFileAttachEnabled(v);
        return persistSettings();
    }

    /**
     * LLM 호출 시 prompt 에 합칠 OOM 컨텍스트 블록을 반환.
     * cached HeapAnalysisResult 의 ThreadInfo 목록에서 oom=true 인 스레드를 집계한다.
     * - OOM 미감지 / filename 누락 / result 미존재 시 빈 문자열 반환 → 호출자가 합치지 않음.
     */
    public String buildOomPromptSection(String filename) {
        if (filename == null || filename.isEmpty()) return "";
        try {
            HeapAnalysisResult r = getCachedResult(filename);
            return r != null ? r.getOomContextSummary() : "";
        } catch (Exception e) {
            logger.debug("[OOM] buildOomPromptSection failed for {}: {}", filename, e.getMessage());
            return "";
        }
    }

    // ── MAT 프로세스 동시성 산정 (메모리 기반 동적) ───────────────────────────

    /**
     * 동시 실행 가능한 MAT 프로세스 수를 (재)산정해 게이트에 반영.
     * 시작 시 + MAT -Xmx 변경 시 호출. config override(>0) 가 있으면 그 값을 사용.
     */
    public synchronized void recomputeMatConcurrency() {
        int computed = computeMaxConcurrentMat();
        matMaxConcurrent = computed;
        matSlots.setMaxPermits(computed);
        logger.info("[MAT Concurrency] 동시 MAT 프로세스 한도 = {} (matXmx={}MB, appXmx={}MB, hostRAM={}MB, cpus={}, override={})",
                computed, getMatHeapSize() / 1048576L, Runtime.getRuntime().maxMemory() / 1048576L,
                hostPhysicalRamBytes() / 1048576L, Runtime.getRuntime().availableProcessors(),
                config.getMatMaxConcurrentProcesses());
    }

    private int computeMaxConcurrentMat() {
        int override = config.getMatMaxConcurrentProcesses();
        if (override > 0) return override; // 운영자 명시 고정값
        long matXmx = getMatHeapSize();
        if (matXmx <= 0) matXmx = 2048L * 1048576L; // ini 읽기 실패 시 보수적 기본 2GB
        long appXmx = Runtime.getRuntime().maxMemory();
        long hostRam = hostPhysicalRamBytes();
        if (hostRam <= 0) return 1; // RAM 미상 → 보수적 1
        // OS/버퍼 여유 20% 확보 후, 앱 힙 제외한 가용분을 MAT -Xmx 로 나눔. CPU 수로도 상한.
        long usable = (long) (hostRam * 0.80) - appXmx;
        int byMem = (int) Math.max(1L, usable / Math.max(matXmx, 256L * 1048576L));
        int byCpu = Math.max(1, Runtime.getRuntime().availableProcessors());
        return Math.max(1, Math.min(byMem, byCpu));
    }

    /** 호스트 물리 RAM(bytes). Linux /proc/meminfo MemTotal. 실패 시 -1. */
    private long hostPhysicalRamBytes() {
        try {
            for (String line : Files.readAllLines(Paths.get("/proc/meminfo"))) {
                if (line.startsWith("MemTotal:")) {
                    String[] p = line.trim().split("\\s+");
                    if (p.length >= 2) return Long.parseLong(p[1]) * 1024L; // kB → bytes
                }
            }
        } catch (Exception e) {
            logger.debug("[System] /proc/meminfo MemTotal 읽기 실패(비 Linux 등): {}", e.toString());
        }
        return -1;
    }

    /** 호스트 가용 메모리(MB). Linux /proc/meminfo MemAvailable. 실패 시 -1. 진단 로깅용. */
    private long hostAvailableRamMb() {
        try {
            for (String line : Files.readAllLines(Paths.get("/proc/meminfo"))) {
                if (line.startsWith("MemAvailable:")) {
                    String[] p = line.trim().split("\\s+");
                    if (p.length >= 2) return Long.parseLong(p[1]) / 1024L; // kB → MB
                }
            }
        } catch (Exception e) {
            logger.debug("[System] /proc/meminfo MemAvailable 읽기 실패(비 Linux 등): {}", e.toString());
        }
        return -1;
    }

    /** 현재 MAT 동시 실행 한도에 도달해 추가 MAT 가 대기해야 하는 상태인지. lazy 대기 안내용. */
    public boolean isMatThrottled() { return matSlots.availablePermits() <= 0; }

    /** 현재 설정된 동시 MAT 한도. */
    public int getMatMaxConcurrent() { return matMaxConcurrent; }

    // ── MAT JVM 힙 메모리 설정 ───────────────────────────────────

    /**
     * MemoryAnalyzer.ini에서 현재 -Xmx 값을 읽어서 바이트 단위로 반환
     */
    public long getMatHeapSize() {
        return readIniJvmArg("-Xmx");
    }

    /**
     * MemoryAnalyzer.ini에서 현재 -Xmx 문자열 반환 (예: "2048m", "8g")
     */
    public String getMatHeapSizeString() {
        return readIniJvmArgString("-Xmx");
    }

    /**
     * MemoryAnalyzer.ini에서 현재 -Xms 값을 바이트 단위로 반환
     */
    public long getMatInitialHeapSize() {
        return readIniJvmArg("-Xms");
    }

    /**
     * MemoryAnalyzer.ini에서 현재 -Xms 문자열 반환
     */
    public String getMatInitialHeapSizeString() {
        return readIniJvmArgString("-Xms");
    }

    /**
     * MemoryAnalyzer.ini의 -Xmx 값을 변경
     */
    public void setMatHeapSize(String newXmx) throws IOException {
        writeIniJvmArg("-Xmx", newXmx);
        // MAT -Xmx 변경 → 동시 실행 한도 재산정(재기동 불필요)
        recomputeMatConcurrency();
    }

    /**
     * MemoryAnalyzer.ini의 -Xms 값을 변경
     */
    public void setMatInitialHeapSize(String newXms) throws IOException {
        writeIniJvmArg("-Xms", newXms);
    }

    private long readIniJvmArg(String prefix) {
        File iniFile = getMatIniFile();
        if (iniFile == null || !iniFile.exists()) return -1;
        try {
            for (String line : Files.readAllLines(iniFile.toPath())) {
                String trimmed = line.trim();
                if (trimmed.startsWith(prefix) && !trimmed.startsWith(prefix + "x") && !trimmed.startsWith(prefix + "s")) {
                    // -Xmx → prefix="-Xmx", 뒤에 값만 추출
                    return parseXmxValue(trimmed.substring(prefix.length()));
                }
            }
        } catch (IOException e) {
            logger.warn("[MAT] Failed to read MemoryAnalyzer.ini: {}", e.getMessage());
        }
        return -1;
    }

    private String readIniJvmArgString(String prefix) {
        File iniFile = getMatIniFile();
        if (iniFile == null || !iniFile.exists()) return null;
        try {
            for (String line : Files.readAllLines(iniFile.toPath())) {
                String trimmed = line.trim();
                if (trimmed.startsWith(prefix) && !trimmed.startsWith(prefix + "x") && !trimmed.startsWith(prefix + "s")) {
                    return trimmed.substring(prefix.length());
                }
            }
        } catch (IOException e) {
            logger.warn("[MAT] Failed to read MemoryAnalyzer.ini: {}", e.getMessage());
        }
        return null;
    }

    private void writeIniJvmArg(String prefix, String newVal) throws IOException {
        File iniFile = getMatIniFile();
        if (iniFile == null || !iniFile.exists()) {
            throw new com.heapdump.analyzer.util.UserFacingIOException("MemoryAnalyzer.ini not found");
        }
        List<String> lines = Files.readAllLines(iniFile.toPath());
        boolean found = false;
        for (int i = 0; i < lines.size(); i++) {
            String trimmed = lines.get(i).trim();
            if (trimmed.startsWith(prefix) && !trimmed.startsWith(prefix + "x") && !trimmed.startsWith(prefix + "s")) {
                String oldVal = trimmed;
                lines.set(i, prefix + newVal);
                found = true;
                logger.info("[MAT] Changed: {} → {}{}", oldVal, prefix, newVal);
                break;
            }
        }
        if (!found) {
            lines.add(prefix + newVal);
            logger.info("[MAT] Added: {}{}", prefix, newVal);
        }
        Files.write(iniFile.toPath(), lines);
    }

    private File getMatIniFile() {
        String cliPath = config.getMatCliPath();
        if (cliPath == null) return null;
        File matDir = new File(cliPath).getParentFile();
        return new File(matDir, "MemoryAnalyzer.ini");
    }

    private long parseXmxValue(String val) {
        val = val.trim().toLowerCase();
        try {
            if (val.endsWith("g")) {
                return Long.parseLong(val.substring(0, val.length() - 1)) * 1024L * 1024L * 1024L;
            } else if (val.endsWith("m")) {
                return Long.parseLong(val.substring(0, val.length() - 1)) * 1024L * 1024L;
            } else if (val.endsWith("k")) {
                return Long.parseLong(val.substring(0, val.length() - 1)) * 1024L;
            } else {
                return Long.parseLong(val);
            }
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    // ── 파일 관리 ────────────────────────────────────────────────

    public String uploadFile(MultipartFile file) throws IOException {
        return uploadFile(file, null);
    }

    /**
     * @param purgeAnalysis 같은 이름으로 남은 옛 분석 결과를 지우는 동작 — 사용자가 고른 경우만 넘긴다(null 이면 거부).
     *                      트랜잭션이 걸리도록 호출자가 이 빈의 {@link #deleteHistoryRecordOnly} 를 넘긴다
     */
    public String uploadFile(MultipartFile file, java.util.function.Consumer<String> purgeAnalysis) throws IOException {
        return fileMgmt.uploadFile(file, allowAllExtensions, this::hasPreservedAnalysis, purgeAnalysis);
    }

    /**
     * 이 이름으로 분석한 결과가 남아 있는가. 힙 덤프는 파일을 지워도 결과를 보존하므로, 파일이 없는데 참이면
     * 같은 이름의 새 파일에 옛 결과가 붙는다. 업로드만 하고 분석하지 않은 기록은 붙을 결과가 없어 세지 않는다.
     */
    public boolean hasPreservedAnalysis(String filename) {
        String name = com.heapdump.analyzer.util.FileTypeRules.listingName(new File(filename).getName());
        return isInProgress(name) || resultDetailRepository.existsByFilename(name)
                || analysisHistoryRepository.findByFilename(name).filter(AnalysisHistoryEntity::hasAnalysis).isPresent();
    }

    // ── 업로드 중복 검사 ─────────────────────────────────────────

    public Map<String, String> checkDuplicate(String filename, long fileSize, String partialHash) {
        return fileMgmt.checkDuplicate(filename, fileSize, partialHash, allowAllExtensions);
    }

    private String formatBytes(long bytes) {
        return FormatUtils.formatBytes(bytes);
    }

    public List<HeapDumpFile> listFiles() {
        return fileMgmt.listFiles(allowAllExtensions);
    }

    private void cleanupDuplicateGzFiles(File[] files) {
        fileMgmt.cleanupDuplicateGzFiles(files);
    }

    public File getFile(String filename) throws IOException {
        return fileMgmt.getFile(filename);
    }

    public void deleteFile(String filename) throws IOException {
        fileMgmt.deleteFile(filename);
    }

    public Map<String, String> loadFileClassifications() {
        return fileMgmt.loadFileClassifications();
    }

    public void removeFileClassification(String filename) throws IOException {
        fileMgmt.removeFileClassification(filename);
    }

    /** 힙덤프 저장소(dumpfiles) — 파일 분류 이동이 원본 위치를 판정할 때 쓴다. */
    public File heapDumpFilesDirectory() {
        return fileMgmt.dumpFilesDirectory();
    }

    public java.util.Optional<AnalysisHistoryEntity> findHistoryEntity(String filename) {
        return analysisHistoryRepository.findByFilename(new File(filename).getName());
    }

    /**
     * 힙 분석 <b>기록만</b> 지운다 — DB 행(이력·상세·refs·AI 인사이트)·메모리 캐시·결과 디렉토리({@code data/{filename}/}).
     * dumpfiles 의 파일은 하나도 건드리지 않는다. 파일을 다른 저장소(GC 로그 등)로 옮긴 뒤 남은 유령 행을 치울 때 쓴다(2026-09-14).
     * <p>⚠ {@link #deleteHistory} 를 대신 쓰지 말 것 — 확장자를 뗀 이름으로 dumpfiles 를 훑어 '관련 인덱스' 를 지우므로
     * {@code gc.log} 에 쓰면 {@code gc.*} 인 다른 파일({@code gc.log.1} 등)까지 삭제한다.
     */
    @Transactional
    public void deleteHistoryRecordOnly(String filename) {
        String safe = new File(filename).getName();
        File resultDir = resultDirectory(safe);
        if (resultDir.exists() && resultDir.isDirectory() && !resultDir.getName().isEmpty()
                && resultDir.getName().equals(safe)) {
            deleteDirectoryRecursively(resultDir);
        }
        resultCache.remove(safe);
        try { analysisHistoryRepository.deleteByFilename(safe); } catch (Exception e) { logger.warn("[DeleteHistoryRecord] analysis_history '{}': {}", safe, e.getMessage()); }
        try { resultDetailRepository.deleteByFilename(safe); } catch (Exception e) { logger.warn("[DeleteHistoryRecord] analysis_result_detail '{}': {}", safe, e.getMessage()); }
        try { dominatorRefsRepository.deleteByFilename(safe); } catch (Exception e) { logger.warn("[DeleteHistoryRecord] analysis_dominator_refs '{}': {}", safe, e.getMessage()); }
        try { aiInsightRepository.deleteByFilename(safe); } catch (Exception e) { logger.warn("[DeleteHistoryRecord] ai_insights '{}': {}", safe, e.getMessage()); }
        logger.info("[DeleteHistoryRecord] Completed (files untouched): {}", safe);
    }

    public void saveFileClassification(String filename, String fileType) throws IOException {
        fileMgmt.saveFileClassification(filename, fileType);
    }

    public Map<String, String> loadCoreExecPairings() {
        return fileMgmt.loadCoreExecPairings();
    }

    public void saveCoreExecPairing(String coreFilename, String execFilename) throws IOException {
        fileMgmt.saveCoreExecPairing(coreFilename, execFilename);
    }

    public void removeCoreExecPairing(String coreFilename) throws IOException {
        fileMgmt.removeCoreExecPairing(coreFilename);
    }

    /**
     * 덤프 파일이 아직 있는가 — 파일 목록 화면의 '삭제된 파일' 판정({@link HeapHistoryAggregator#buildHistory} 가
     * {@link #listFiles()} 에 없으면 삭제됨으로 본다)과 같은 기준. 지운 파일의 기록 영구 삭제는 ADMIN 만(보안 조치 S2-001).
     */
    public boolean isDumpFilePresent(String filename) {
        return presentDumpFileNames().contains(new File(filename).getName());
    }

    /** 지금 있는 덤프 파일 이름 — 일괄 처리에서 {@link #isDumpFilePresent} 를 파일마다 부르면 디렉터리를 매번 훑으므로 한 번만 읽는다. */
    public Set<String> presentDumpFileNames() {
        Set<String> names = new HashSet<>();
        for (HeapDumpFile f : listFiles()) names.add(f.getName());
        return names;
    }

    /**
     * 히스토리 삭제: 분석 결과 디렉토리 + 인덱스 파일 + 메모리 캐시 삭제
     * @param deleteHeapDump true이면 힙덤프 파일도 함께 삭제
     * @param deleteAiChat   true이면 이 파일에 연결된 AI 채팅도 삭제
     * @param chatOwner      채팅 삭제 범위 — {@code null} 이면 <b>모든 사용자</b>의 채팅(ADMIN 전용), 아니면 그 사용자 것만.
     *                       채팅은 사용자별 비공개 자원이라 USER 요청은 반드시 본인 이름을 넘긴다(보안 조치 S2-004).
     */
    @Transactional
    public void deleteHistory(String filename, boolean deleteHeapDump, boolean deleteAiChat, String chatOwner) throws IOException {
        String safe = new File(filename).getName();
        logger.info("[DeleteHistory] Started: filename={}, deleteHeapDump={}", safe, deleteHeapDump);

        // ⚠ 순서가 계약이다(보안 조치 S6-005, 함정 151): DB 를 먼저 지우고 flush → 파일. 어느 쪽이든 실패하면 던져서 DB 를 되돌린다.
        //   종전엔 파일을 먼저 지우고 DB 예외를 WARN 으로 삼켜, 덤프가 남아도 "삭제 완료" 였고 DB 오류는 파일이 사라진 뒤 500 이었다.
        // 1) DB 레코드 (analysis_history + analysis_result_detail + refs + ai_insights + 선택: 채팅)
        analysisHistoryRepository.deleteByFilename(safe);
        resultDetailRepository.deleteByFilename(safe);
        dominatorRefsRepository.deleteByFilename(safe);
        aiInsightRepository.deleteByFilename(safe);
        if (deleteAiChat) {
            if (chatOwner == null) {
                aiChatMessageRepository.deleteByFilename(safe);
                aiChatSessionRepository.deleteByFilename(safe);
                logger.info("[DeleteHistory] DB ai_chat_messages/sessions deleted: {} scope=all-users", safe);
            } else {
                aiChatMessageRepository.deleteByFilenameAndUsername(safe, chatOwner);
                int sessions = aiChatSessionRepository.deleteByFilenameAndUsername(safe, chatOwner);
                logger.info("[DeleteHistory] DB ai_chat_messages/sessions deleted: {} scope=owner({}) sessions={}",
                        safe, chatOwner, sessions);
            }
        }
        analysisHistoryRepository.flush();   // 파생 delete 는 flush 때 실행된다 — DB 오류를 파일을 지우기 전에 드러낸다

        FileDeletes del = new FileDeletes(logger, "DeleteHistory");
        if (deleteHeapDump) {
            // 2) 힙덤프 원본·압축본·작업 복사본 — 셋 다 덤프 내용이다
            File file = new File(config.getDumpFilesDirectory(), safe);
            if (file.isFile()) {
                long fileSize = file.length();
                if (del.file(file)) logger.info("[DeleteHistory] Heap dump deleted: {}, size={}", safe, formatBytes(fileSize));
            }
            del.file(new File(tmpDirectory(), safe));
            del.file(new File(config.getDumpFilesDirectory(), safe + ".gz"));
            del.requireAllDeleted("분석 결과와 기록은 그대로 두었습니다.");
        }

        // 3) MAT 인덱스 파일 삭제 (baseName.*.index, baseName.threads 등)
        //    보안 조사 S3-008: MAT 산출물 이름만 지운다. 종전 '{base}.' 접두 일치는 deleteHeapDump=true 일 때
        //    이름 앞부분이 같은 다른 덤프(app.prod.hprof 등)까지 지웠다. 이 덤프 자체와 .gz 는 2) 에서 지운다.
        String baseName = stripExtension(safe);
        File[] relatedFiles = dumpFilesDirectory().listFiles((dir, name) -> FileManagementService.isMatArtifactOf(baseName, name));
        if (relatedFiles != null) {
            for (File related : relatedFiles) {
                if (related.isFile()) del.file(related);
            }
        }

        // 4) 분석 결과 디렉토리 삭제 (mat.log, ZIPs 등)
        File resultDir = resultDirectory(safe);
        if (resultDir.isDirectory() && del.tree(resultDir)) {
            logger.info("[DeleteHistory] Result directory deleted: {}", resultDir.getAbsolutePath());
        }
        del.requireAllDeleted("분석 기록은 그대로 두었습니다.");

        // 5) 메모리 캐시 제거
        resultCache.remove(safe);
        domRefSidecarCache.remove(safe);

        logger.info("[DeleteHistory] Completed: filename='{}', heapDumpDeleted={}", safe, deleteHeapDump);
    }

    // ── 캐시 조회 / 삭제 ─────────────────────────────────────────

    public HeapAnalysisResult getCachedResult(String filename) {
        String safe = new File(filename).getName();
        HeapAnalysisResult cached = resultCache.get(safe);
        if (cached != null) {
            syncGzFileSize(cached, safe);
            return cached;
        }

        HeapAnalysisResult r = loadResultDetailFromDb(safe);
        if (r != null && (r.getAnalysisStatus() == HeapAnalysisResult.AnalysisStatus.SUCCESS
                || r.getAnalysisStatus() == HeapAnalysisResult.AnalysisStatus.ERROR)) {
            attachMatLog(r);
            if (r.getAnalysisStatus() == HeapAnalysisResult.AnalysisStatus.SUCCESS) {
                sanitizeCachedHtml(r);
            }
            syncGzFileSize(r, safe);
            resultCache.put(safe, r);
            return r;
        }
        return null;
    }

    /** gz 파일이 있고 아직 fileSize에 반영되지 않은 경우 originalFileSize/fileSize를 동기화. */
    private void syncGzFileSize(HeapAnalysisResult r, String safe) {
        if (r.getFileSize() <= 0) return;
        File gzFile = new File(config.getDumpFilesDirectory(), safe + ".gz");
        if (gzFile.exists() && r.getOriginalFileSize() <= r.getFileSize()) {
            r.setOriginalFileSize(r.getFileSize());
            r.setFileSize(gzFile.length());
        }
    }

    /** @return 결과 디렉토리까지 모두 지웠으면 true. 못 지운 것이 있어도 DB·메모리의 결과는 지운다(S6-005). */
    public boolean clearCache(String filename) {
        String safe = new File(filename).getName();
        resultCache.remove(safe);
        domRefSidecarCache.remove(safe);
        File resultDir = resultDirectory(safe);
        boolean filesCleared = true;
        if (resultDir.exists() && resultDir.isDirectory()) {
            filesCleared = new FileDeletes(logger, "ClearCache").tree(resultDir);
            if (filesCleared) logger.info("Result directory deleted: {}", resultDir.getAbsolutePath());
        }
        // 상세 결과·refs 는 DB 가 원본 — 함께 지우지 않으면 재분석 직전 조회에서 옛 결과가 되살아난다.
        deleteResultDetailFromDb(safe);
        deleteDominatorRefsFromDb(safe);
        logger.info("Cache cleared: {} filesCleared={}", safe, filesCleared);
        return filesCleared;
    }

    private void deleteDirectoryRecursively(File dir) {
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isDirectory()) {
                    deleteDirectoryRecursively(f);
                } else if (!f.delete()) {
                    logger.warn("[FileCleanup] 삭제 실패: {}", f.getAbsolutePath());
                }
            }
        }
        if (!dir.delete()) logger.warn("[FileCleanup] 디렉토리 삭제 실패: {}", dir.getAbsolutePath());
    }

    // ── SSE 기반 비동기 분석 ─────────────────────────────────────

    /** 현재 큐 대기 수 (API 노출용) */
    public int getQueueSize() { return queueSize.get(); }

    /** 현재 분석 중인 파일명 (API 노출용) */
    public String getCurrentAnalysisFilename() { return currentAnalysisFilename; }

    /** 지정 파일의 실제 분석 시작 시각(epoch millis). 미기록(대기 중/미시작)이면 null. (경과 시간 표기용) */
    public Long getAnalysisStartEpoch(String filename) {
        if (filename == null) return null;
        return analysisStartEpoch.get(new File(filename).getName());
    }

    /** 진행 중(실행+큐 대기)인 모든 파일명 목록 (목록 페이지의 '분석 중' 애니메이션 버튼용) */
    public java.util.List<String> getInProgressFilenames() {
        java.util.List<String> names = new java.util.ArrayList<>();
        activeTasks.forEach((name, task) -> {
            if (task != null && !task.isDone()) names.add(name);
        });
        return names;
    }

    /** 명시적 분석 취소 (API 호출용) */
    public boolean cancelAnalysis(String filename) {
        String safe = new File(filename).getName();
        boolean cancelled = false;
        java.util.concurrent.Future<?> task = activeTasks.remove(safe);
        if (task != null && !task.isDone()) {
            logger.info("[Analysis] Cancel requested via API: {}", safe);
            cancelled = task.cancel(true);
        } else {
            logger.info("[Analysis] Cancel requested but no active task found: {}", safe);
        }
        // 스레드 인터럽트만으로는 MAT 자식 프로세스가 오펀으로 잔존 → 프로세스 트리 즉시 강제 종료
        Process mat = activeMatProcesses.remove(safe);
        if (mat != null && mat.isAlive()) {
            long kids = killMatProcessTree(mat, "cancel-api");
            // 종료 실패 방어: 5초 내 종료 확인 → 실패 시 1회 재시도 → 그래도 살아있으면 ERROR (수동 확인 필요)
            if (confirmProcessDead(mat, 5)) {
                logger.info("[Cancel] MAT 프로세스 트리 종료 확인: {} (pid={}, 자식={}개)", safe, mat.pid(), kids);
            } else {
                logger.error("[Cancel] MAT 프로세스 5초 내 미종료 — 재시도: {} (pid={})", safe, mat.pid());
                killMatProcessTree(mat, "cancel-retry");
                if (confirmProcessDead(mat, 3)) {
                    logger.warn("[Cancel] MAT 프로세스 재시도 후 종료: {} (pid={})", safe, mat.pid());
                } else {
                    logger.error("[Cancel] MAT 프로세스 강제 종료 최종 실패 — 잔존 가능, 수동 확인 필요: {} (pid={})", safe, mat.pid());
                }
            }
            cancelled = true;
        }
        return cancelled;
    }

    /**
     * MAT 프로세스와 그 자식(java 등)을 모두 강제 종료. 반환: 종료 시도한 자식 수.
     * {@code ParseHeapDump.sh} 는 MAT 를 exec 하지 않고 자식으로 띄우므로 {@code sh} 만 죽이면 MAT 본체가 고아로 남는다 —
     * 시간 초과·취소·중단 모든 경로가 이것을 쓴다(보안 조사 S4-006).
     */
    private static long killMatProcessTree(Process p, String ctx) {
        return com.heapdump.analyzer.util.ProcessTrees.destroyTree(p, logger, "mat:" + ctx);
    }

    /**
     * MAT 종료와 출력 리더를 기다린다 (보안 조사 S4-006).
     *
     * <p>종전엔 {@code waitFor(제한)} 바로 뒤에 <b>시간 제한 없는 {@code reader.join()}</b> 이 있었다. 리더는 MAT 가 표준 출력을
     * 닫을 때(=끝날 때)까지 읽으므로, 제한 시간이 지나도 join 에서 멈춰 아래의 강제 종료 줄에 가지 못했다 — 힙 분석 30분 제한이
     * 아예 동작하지 않았고 그동안 MAT 슬롯을 쥐고 있었다. 지금은 시간이 넘으면 <b>먼저 트리를 죽이고</b> 리더를 상한까지만 기다린다.
     * 정상 종료여도 리더는 {@code drainMs} 까지만 기다린다(고아가 파이프를 쥐고 있으면 끝나지 않는다).
     *
     * @return true = 제한 시간 안에 끝남, false = 시간 초과로 트리를 죽임
     */
    static boolean awaitMatProcess(Process process, Thread reader, long timeoutMs, long drainMs, String ctx)
            throws InterruptedException {
        boolean finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
        if (!finished) {
            long kids = killMatProcessTree(process, ctx + "-timeout");
            boolean dead = confirmProcessDead(process, 5);
            logger.warn("[MAT] 제한 시간 초과 — 프로세스 트리 종료: {} (pid={}, 자식={}개, 종료확인={})",
                    ctx, safePid(process), kids, dead);
        }
        if (!com.heapdump.analyzer.util.ProcessTrees.joinQuietly(reader, drainMs)) {
            logger.warn("[MAT] 출력 리더가 {}ms 안에 끝나지 않음 — 출력이 잘렸을 수 있다: {}", drainMs, ctx);
        }
        return finished;
    }

    /** 종료 후 실제로 죽었는지 확인 (bounded wait). 인터럽트 안전. true=종료 확인. */
    private static boolean confirmProcessDead(Process p, long waitSeconds) {
        if (p == null) return true;
        try { return p.waitFor(waitSeconds, TimeUnit.SECONDS); }
        catch (InterruptedException ie) { Thread.currentThread().interrupt(); return !p.isAlive(); }
    }

    /** 예외 메시지 안전 추출 (null 시 클래스명). */
    private static String msgOf(Throwable t) {
        if (t == null) return "null";
        return (t.getMessage() != null && !t.getMessage().isEmpty()) ? t.getMessage() : t.getClass().getSimpleName();
    }

    /** 프로세스 pid 안전 추출 (이미 종료돼 조회 실패 시 -1). */
    private static long safePid(Process p) {
        try { return p != null ? p.pid() : -1; } catch (Exception e) { return -1; }
    }

    public boolean isInProgress(String filename) {
        String safe = new File(filename).getName();
        Future<?> task = activeTasks.get(safe);
        return task != null && !task.isDone();
    }

    public AnalysisProgress getLastProgress(String filename) {
        return lastProgressCache.get(new File(filename).getName());
    }

    public java.util.List<String> getRecentLogs(String filename) {
        java.util.concurrent.ConcurrentLinkedDeque<String> deque =
                logCache.get(new File(filename).getName());
        return deque == null ? java.util.Collections.emptyList() : new java.util.ArrayList<>(deque);
    }

    public Future<?> analyzeWithProgress(String filename, SseEmitter emitter) {
        final String safe = new File(filename).getName();

        // 없는 파일은 대기열에 넣지 않는다 — 넣으면 슬롯을 기다린 뒤에야 없다는 것을 안다(S7-001)
        if (!isInProgress(safe) && !hasAnalysisSource(safe)) {
            logger.info("[Analysis] Rejected: {} — 파일 없음", safe);
            closeWith(emitter, AnalysisProgress.error(safe, "파일을 찾을 수 없습니다: " + safe));
            return null;
        }

        // 등록(putIfAbsent)이 제출보다 먼저다 — 확인하고 제출한 뒤에 등록하면 동시 요청이 둘 다 실행된다(S7-013)
        final java.util.concurrent.atomic.AtomicBoolean claimed = new java.util.concurrent.atomic.AtomicBoolean();
        final Future<?>[] self = new Future<?>[1];
        java.util.concurrent.FutureTask<Void> task = new java.util.concurrent.FutureTask<>(() -> {
            if (claimed.compareAndSet(false, true)) runAnalysisTask(safe, emitter, self[0]);
        }, null) {
            /** 시작하기 전에 취소된 작업은 본문의 finally 가 돌지 않는다 — 대기 건수·등록·대기열 자리를 여기서 돌려준다. */
            @Override protected void done() {
                if (!claimed.compareAndSet(false, true)) return;
                queueSize.decrementAndGet();
                activeTasks.remove(safe, this);
                executor.remove(this);
                completeQuietly(emitter);
            }
        };
        self[0] = task;

        Future<?> running = activeTasks.putIfAbsent(safe, task);
        if (running != null && !(running.isDone() && activeTasks.replace(safe, running, task))) {
            logger.info("[Analysis] Duplicate blocked: {} is already in progress", safe);
            closeWith(emitter, AnalysisProgress.alreadyAnalyzing(safe));
            return null;  // null = 새로 시작하지 않음
        }

        queueSize.incrementAndGet();
        try {
            executor.execute(task);
        } catch (RejectedExecutionException e) {
            claimed.set(true);   // 아래에서 직접 정리한다
            queueSize.decrementAndGet();
            activeTasks.remove(safe, task);
            logger.warn("[Analysis] action=analyze-rejected reason=queue-full file={} active={} waiting={} — analysis.thread-pool.* 로 늘릴 수 있다",
                    safe, executor.getActiveCount(), executor.getQueue().size());
            closeWith(emitter, AnalysisProgress.rejected(safe, "대기 중인 분석이 많아 지금은 시작할 수 없습니다. 잠시 뒤 다시 시도해 주세요."));
            return null;
        }
        return task;
    }

    /** 분석할 원본이 있는가 — {@link #runAnalysisTask} 가 찾는 자리(dumpfiles 의 원본·.gz, 옛 루트)와 같아야 한다. */
    private boolean hasAnalysisSource(String safe) {
        return new File(config.getDumpFilesDirectory(), safe).exists()
                || new File(config.getDumpFilesDirectory(), safe + ".gz").exists()
                || new File(config.getHeapDumpDirectory(), safe).exists();
    }

    /** 시작하지 않는 요청에 한 번 알리고 닫는다. Observer 캐시에 남기지 않는다 — 돌고 있는 분석의 상태를 덮거나, 없는 이름이 쌓인다. */
    private void closeWith(SseEmitter emitter, AnalysisProgress progress) {
        try {
            emitter.send(SseEmitter.event().name("progress").data(objectMapper.writeValueAsString(progress)));
            emitter.complete();
        } catch (Exception e) {
            try { emitter.completeWithError(e); }
            catch (Exception completeErr) { logger.debug("[Analysis] 안내 SSE 종료 실패: {}", completeErr.toString()); }
        }
    }

    private static void completeQuietly(SseEmitter emitter) {
        try { emitter.complete(); }
        catch (Exception e) { logger.debug("[Analysis] SSE complete 실패(이미 닫힘): {}", e.toString()); }
    }

    /** 분석 본문 — 분석 스레드에서 돈다. {@code self} 는 activeTasks 에 등록된 자기 자신이다. */
    private void runAnalysisTask(String safe, SseEmitter emitter, Future<?> self) {
        long startTime = System.currentTimeMillis();
        File tmpFile = new File(tmpDirectory(), safe);
        boolean analysisSuccess = false;
        boolean semaphoreAcquired = false;
        try {
            // ── 큐 대기: 세마포어를 즉시 획득할 수 없으면 대기 상태를 SSE로 전송 ──
            if (!analysisSemaphore.tryAcquire()) {
                logger.info("[Analysis] Queued: {} (queue size: {}, running: {})",
                        safe, queueSize.get(), currentAnalysisFilename);
                // 즉시 첫 QUEUED 상태 전송 (3초 대기 없이)
                sendProgress(emitter, AnalysisProgress.queued(safe,
                        queueSize.get() - 1, currentAnalysisFilename));
                // 대기 중 SSE 업데이트를 주기적으로 전송
                while (!analysisSemaphore.tryAcquire(3, java.util.concurrent.TimeUnit.SECONDS)) {
                    int pos = queueSize.get() - 1; // 현재 실행 중인 것 제외
                    String current = currentAnalysisFilename;
                    sendProgress(emitter, AnalysisProgress.queued(safe, pos, current));
                    if (Thread.currentThread().isInterrupted()) {
                        throw new InterruptedException("Cancelled while queued");
                    }
                }
                logger.info("[Analysis] Dequeued, starting: {} (waited {}ms)",
                        safe, System.currentTimeMillis() - startTime);
            }
            semaphoreAcquired = true;
            currentAnalysisFilename = safe;
            // Observer 로그 캐시 리셋 (새 분석 시작 시 이전 로그 제거)
            logCache.put(safe, new java.util.concurrent.ConcurrentLinkedDeque<>());

            sendProgress(emitter, AnalysisProgress.step(safe, 3, "힙 덤프 파일 확인 중..."));

            // dumpfiles에서 원본 파일 탐색
            File sourceFile = new File(config.getDumpFilesDirectory(), safe);
            File gzFile = new File(config.getDumpFilesDirectory(), safe + ".gz");

            if (sourceFile.exists() && gzFile.exists()) {
                long gzSize = gzFile.length();
                if (gzFile.delete()) {
                    logger.info("[Analysis] 중복 .gz 파일 삭제: {} ({})", gzFile.getName(), formatBytes(gzSize));
                }
            } else if (!sourceFile.exists() && gzFile.exists()) {
                sendProgress(emitter, AnalysisProgress.step(safe, 4, "압축 해제 중..."));
                decompressDumpFile(gzFile, sourceFile);
                logger.info("[Analysis] Decompressed .gz file for re-analysis: {}", safe);
            } else if (!sourceFile.exists()) {
                // fallback: 기존 heapdumps 루트 디렉토리 탐색 (마이그레이션 호환)
                sourceFile = new File(config.getHeapDumpDirectory(), safe);
                if (!sourceFile.exists()) {
                    sendProgress(emitter, AnalysisProgress.error(safe, "파일을 찾을 수 없습니다: " + safe));
                    emitter.complete();
                    return;
                }
                logger.info("[Analysis] File found in legacy root dir: {}", safe);
            }

            // 디스크 여유 공간 체크 후 tmp로 copy
            long freeSpace = tmpDirectory().getUsableSpace();
            long sourceSize = sourceFile.length();
            if (freeSpace < sourceSize * 2) {  // 압축 여유분 포함
                String msg = String.format("디스크 여유 공간 부족: 필요 %s, 여유 %s",
                        formatBytes(sourceSize * 2), formatBytes(freeSpace));
                sendProgress(emitter, AnalysisProgress.error(safe, msg));
                emitter.complete();
                return;
            }

            sendProgress(emitter, AnalysisProgress.step(safe, 4, "분석용 임시 파일 복사 중..."));
            Files.copy(sourceFile.toPath(), tmpFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            logger.info("[Analysis] Copied to tmp: {} ({}) → tmp/", safe, formatBytes(sourceSize));

            File dumpFile = tmpFile;  // MAT CLI는 tmp 파일로 실행

            sendProgress(emitter, AnalysisProgress.step(safe, 5, "파일 확인 완료"));

            // MAT CLI 사전 검증
            if (!config.isMatCliReady()) {
                String matErr = config.getMatCliStatusMessage();
                logger.error("[Analysis] MAT CLI is not ready: {}", matErr);
                sendProgress(emitter, AnalysisProgress.error(safe,
                        "MAT CLI를 사용할 수 없습니다: " + matErr
                        + " — 관리자에게 MAT CLI 설치 상태를 확인해 주세요."));
                emitter.complete();
                return;
            }

            File resultDir = resultDirectory(safe);
            Files.createDirectories(resultDir.toPath());

            sendProgress(emitter, AnalysisProgress.step(safe, 10,
                    "MAT CLI 초기화 중... (" + formatSize(dumpFile.length()) + ")"));

            String matLog = runMatCliWithProgress(dumpFile.getAbsolutePath(), safe, resultDir, emitter);

            sendProgress(emitter, AnalysisProgress.parsing(safe, 85, "분석 리포트 파싱 중..."));
            Thread.sleep(300);

            String base = stripExtension(safe);
            moveZipsToResultDir(base, resultDir);
            moveArtifactsToResultDir(base, safe, resultDir);

            sendProgress(emitter, AnalysisProgress.parsing(safe, 88, "Overview 파싱 중..."));
            MatParseResult parsed = parser.parse(resultDir.getAbsolutePath(), base);
            if (!parsed.hasData()) {
                // heapDumpDir fallback은 정확히 base 이름이 일치하는 ZIP만 사용
                // (다른 분석 결과의 ZIP을 잘못 매칭하는 것을 방지)
                logger.warn("ZIP not in resultDir, fallback to heapDumpDir (strict match for base='{}')", base);
                parsed = parser.parse(config.getHeapDumpDirectory(), base);
                if (!parsed.hasData()) {
                    logger.warn("[Analysis] No matching ZIPs found for '{}' in heapDumpDir either", base);
                }
            }

            sendProgress(emitter, AnalysisProgress.parsing(safe, 93, "Top Components 분석 중..."));
            Thread.sleep(200);
            sendProgress(emitter, AnalysisProgress.parsing(safe, 96, "Leak Suspects 분석 중..."));
            Thread.sleep(200);
            sendProgress(emitter, AnalysisProgress.parsing(safe, 99, "결과 조립 중..."));

            // dumpfiles의 원본 파일 참조 (크기 정보 등에 사용)
            File originalFile = new File(config.getDumpFilesDirectory(), safe);
            if (!originalFile.exists()) {
                originalFile = new File(config.getHeapDumpDirectory(), safe);  // fallback
            }

            HeapAnalysisResult result = buildResult(safe, originalFile, parsed, matLog);
            result.setOriginalFileSize(originalFile.length());
            result.setAnalysisTime(System.currentTimeMillis() - startTime);

            // OOM 감지 시: 힙의 OutOfMemoryError 인스턴스에서 실제 throw 된 정확한 종류 추출
            // (preallocated 템플릿 배제 — 스레드 local 참조와 교집합). dumpFile(tmp) 은 finally 전까지 존재.
            // <init> 프레임이 없는 종류(네이티브 스레드 생성 실패 / 다이렉트 버퍼)도 잡기 위해
            // OOM-prone 프레임이 있는 스레드가 있으면 함께 실행.
            if (result.getOomThreadCount() > 0 || hasOomProneThread(result)) {
                sendProgress(emitter, AnalysisProgress.parsing(safe, 99, "OOM 종류 정밀 분석 중..."));
                enrichThrownOomMessage(result, dumpFile, resultDir);
            }

            // System Properties 추출 (JDK/OS/WAS 식별·버전). dumpFile(tmp)·인덱스 존재 구간.
            sendProgress(emitter, AnalysisProgress.parsing(safe, 99, "System Properties 추출 중..."));
            enrichSystemProperties(result, dumpFile, resultDir);

            // Class Histogram 500행 확장 (Overview 는 25행). tmp 덤프·인덱스가 아직 있는 구간에서 1회.
            sendProgress(emitter, AnalysisProgress.parsing(safe, 99, "Class Histogram 확장 조회 중 (최대 500 클래스)..."));
            enrichWideHistogram(result, dumpFile, resultDir, base);

            // Heap 데이터가 없으면 분석 실패로 처리
            boolean hasHeapData = result.getTotalHeapSize() > 0 || result.getUsedHeapSize() > 0;
            if (!hasHeapData) {
                result.setAnalysisStatus(HeapAnalysisResult.AnalysisStatus.ERROR);
                result.setErrorMessage("Heap data not available — MAT ZIP 파싱 결과에 힙 데이터가 없습니다.");
                resultCache.put(safe, result);
                persistResult(result, resultDir);
                saveAnalysisToDb(result);
                analysisSuccess = true;
                sendProgress(emitter, AnalysisProgress.error(safe, "Heap data not available"));
                logger.warn("[Analysis] No heap data for {}, marked as ERROR", safe);
            } else {
                result.setAnalysisStatus(HeapAnalysisResult.AnalysisStatus.SUCCESS);
                resultCache.put(safe, result);
                persistResult(result, resultDir);
                saveAnalysisToDb(result);
                analysisSuccess = true;

                // 취소가 분석 성공 직후 경계 구간에 도달한 경우: 후속 압축/precompute 를 건너뛴다.
                // (결과는 이미 SUCCESS 로 저장 완료 — precompute 미제출로 "취소 시 미작동" 보장)
                if (Thread.currentThread().isInterrupted()) {
                    logger.info("[Analysis] 취소 감지 — 후속 압축/precompute 건너뜀 (분석 결과는 SUCCESS 저장 완료): {}", safe);
                } else {
                    // 분석 완료 후 dumpfiles 원본 gzip 압축
                    if (compressAfterAnalysis) {
                        File dumpOriginal = new File(config.getDumpFilesDirectory(), safe);
                        if (!dumpOriginal.exists()) {
                            dumpOriginal = new File(config.getHeapDumpDirectory(), safe);
                        }
                        compressDumpFile(dumpOriginal);
                    }

                    // Dominator Refs 사전계산 (백그라운드 직렬). 압축 후 호출 → .gz 해제 경로 결정적.
                    precomputeDominatorRefsAsync(safe);
                }

                sendProgress(emitter, AnalysisProgress.completed(safe, "/analyze/result/" + safe));
                logger.info("[Analysis] Done: {} in {}ms", safe, result.getAnalysisTime());
            }

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.info("[Analysis] Interrupted (client disconnect or shutdown): {}", safe);
        } catch (Exception e) {
            if (Thread.currentThread().isInterrupted()) {
                logger.info("[Analysis] Interrupted during processing: {}", safe);
            } else {
                logger.error("[Analysis] Failed for {}", safe, e);
                String errMsg = PublicErrors.only(logger, "분석하지 못했습니다", e);   // DB·SSE 로 나간다(S6-006)
                sendProgress(emitter, AnalysisProgress.error(safe, errMsg));

                // 분석 실패 결과를 resultCache + 디스크에 저장 (파일 삭제 전까지 유지)
                try {
                    File origFile = new File(config.getDumpFilesDirectory(), safe);
                    if (!origFile.exists()) origFile = new File(config.getHeapDumpDirectory(), safe);
                    File finalFile = origFile;

                    HeapAnalysisResult errorResult = new HeapAnalysisResult();
                    errorResult.setFilename(safe);
                    errorResult.setFileSize(finalFile.exists() ? finalFile.length() : 0);
                    errorResult.setLastModified(finalFile.exists() ? finalFile.lastModified() : System.currentTimeMillis());
                    errorResult.setFormat(getExtension(safe).toUpperCase());
                    errorResult.setAnalysisStatus(HeapAnalysisResult.AnalysisStatus.ERROR);
                    errorResult.setErrorMessage(errMsg);
                    errorResult.setAnalysisTime(System.currentTimeMillis() - startTime);

                    // MAT CLI 로그가 있으면 에러 결과에도 포함
                    File errorResultDir = resultDirectory(safe);
                    File matLogFile = new File(errorResultDir, MAT_LOG_FILE);
                    if (matLogFile.exists()) {
                        try {
                            errorResult.setMatLog(new String(Files.readAllBytes(matLogFile.toPath()),
                                    java.nio.charset.StandardCharsets.UTF_8));
                        } catch (Exception logEx) {
                            logger.warn("[Analysis] Failed to read mat.log for error result: {}",
                                    logEx.getMessage() != null ? logEx.getMessage() : logEx.getClass().getSimpleName());
                        }
                    }
                    Files.createDirectories(errorResultDir.toPath());
                    resultCache.put(safe, errorResult);
                    persistResult(errorResult, errorResultDir);
                    saveAnalysisToDb(errorResult);
                    analysisSuccess = true; // tmp 파일 삭제 방지 (이미 이동 완료)
                    logger.info("[Analysis] Error result saved for: {}", safe);
                } catch (Exception saveEx) {
                    String saveErrMsg = saveEx.toString();   // 로그 전용
                    logger.warn("[Analysis] Failed to save error result for {}: {}", safe, saveErrMsg);
                }
            }
        } finally {
            // tmp 정리는 슬롯을 놓기 전에, 슬롯을 얻은 작업만 한다 — 작업본 이름이 파일 이름이라 다음 분석의 것을 지울 수 있다(S7-013).
            // 원본은 dumpfiles 에 그대로 있다.
            if (semaphoreAcquired && tmpFile.exists()) {
                boolean deleted = tmpFile.delete();
                // 취소로 방금 종료된 MAT 가 파일 핸들을 놓을 때까지 짧게 재시도 (인터럽트 안전)
                for (int i = 0; i < 3 && !deleted && tmpFile.exists(); i++) {
                    try { Thread.sleep(500); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                    deleted = tmpFile.delete();
                }
                if (deleted || !tmpFile.exists()) {
                    logger.info("[Analysis] Tmp file cleaned up: {}", safe);
                } else {
                    logger.error("[Analysis] Tmp file 정리 최종 실패 — 잔존 프로세스/권한 확인 필요: {} ({}, {} bytes)",
                            safe, tmpFile.getAbsolutePath(), tmpFile.length());
                }
            }
            queueSize.decrementAndGet();
            activeTasks.remove(safe, self);   // 취소 뒤 새로 등록된 같은 이름의 작업은 건드리지 않는다
            if (semaphoreAcquired) {
                // 재진입 경과시간 이어보기용 시작 시각 정리 (취소·오류·정상 종료 모두 포함 — 재실행 시 새 시작 시각 재기록)
                analysisStartEpoch.remove(safe);
                currentAnalysisFilename = null;
                analysisSemaphore.release();
            }
            completeQuietly(emitter);
            deadEmitters.remove(emitter);  // dead-emitter 집합 누수 방지
        }
    }

    // ── MAT CLI 실행 ─────────────────────────────────────────────

    private String runMatCliWithProgress(String dumpPath, String filename,
                                          File resultDir, SseEmitter emitter)
            throws IOException, InterruptedException {

        List<String> cmd = new ArrayList<>();
        cmd.add("sh");
        cmd.add(config.getMatCliPath());
        cmd.add(dumpPath);

        if (keepUnreachableObjects) {
            cmd.add("-keep_unreachable_objects");
            logger.info("MAT option: -keep_unreachable_objects ENABLED");
        }

        cmd.add("org.eclipse.mat.api:overview");
        cmd.add("org.eclipse.mat.api:top_components");
        cmd.add("org.eclipse.mat.api:suspects");
        cmd.add("-command=dominator_tree -groupBy NONE");
        cmd.add("org.eclipse.mat.api:query");

        logger.info("Running MAT CLI: {}", String.join(" ", cmd));
        sendProgress(emitter, AnalysisProgress.step(filename, 15, "MAT CLI 실행 중..."));

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().put("MALLOC_ARENA_MAX", "2");
        pb.directory(resultDir);
        pb.redirectErrorStream(true);

        // 메모리 보호: 분석 MAT 도 동시 MAT 게이트를 점유(precompute/lazy 와 공용 한도)
        // 진단(B-3): 슬롯 대기 시간과 MAT 실제 파싱(서브프로세스) wall time 을 분리 측정해
        //          "파싱이 느림" 회귀의 원인(슬롯 대기 vs 연산/메모리 thrashing)을 구분 가능하게 한다.
        logger.info("[MAT Concurrency] 분석 '{}' MAT spawn 직전 — 한도={}, 가용슬롯={}, 가용메모리={}MB",
                filename, matMaxConcurrent, matSlots.availablePermits(), hostAvailableRamMb());
        if (matSlots.availablePermits() <= 0) {
            logger.info("[MAT Concurrency] 분석 '{}' 슬롯 대기 — 동시 MAT 한도({}) 도달", filename, matMaxConcurrent);
        }
        final String procKey = new File(filename).getName();
        Process process = null;                       // finally 참조용 (hoist)
        long slotWaitStart = System.currentTimeMillis();
        matSlots.acquire();
        long slotWaitMs = System.currentTimeMillis() - slotWaitStart;
        long matSpawnStart = System.currentTimeMillis();
        try {
        process = pb.start();
        liveMatProcesses.add(process);                // 앱 종료 때 정리 대상 (S4-006)
        activeMatProcesses.put(procKey, process);     // 취소 API가 참조할 수 있도록 등록
        final Process proc = process;                 // 람다 캡처용 effectively-final
        final int[] pct = {15};
        final int[] lineCount = {0};
        final String[] phase = {"init"};  // init → overview → top_components → suspects
        StringBuilder output = new StringBuilder();

        final Thread callerThread = Thread.currentThread();
        // MAT 출력 리더를 전용 데몬 스레드로 실행 (분석 executor 스레드 고갈 방지)
        Thread readerThread = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(proc.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    output.append(line).append('\n');
                    lineCount[0]++;
                    if (callerThread.isInterrupted()) break;

                    // 리포트 단계 감지 (MAT CLI Subtask 출력 패턴 기반)
                    // 단방향 진행만 허용 — 이미 더 뒤 단계라면 같은/이전 단계 Subtask 라인이 재등장해도 무시.
                    // (MAT 출력은 suspects 진행 중에도 "Subtask: Top Component..." 같은 라인을 다시 내보낼 수 있어
                    //  단순 phase 불일치 가드로는 pct 가 역행할 수 있음.)
                    int curRank = phaseRank(phase[0]);
                    if (line.startsWith("Subtask: System Overview") && phaseRank("overview") > curRank) {
                        phase[0] = "overview";
                        pct[0] = Math.max(pct[0], 40);
                        logger.info("[MAT CLI] Report phase: overview (line {})", lineCount[0]);
                        sendProgress(emitter, AnalysisProgress.reportLog(filename, pct[0], line,
                                "overview", "Overview 리포트 생성 중..."));
                        continue;
                    } else if (line.startsWith("Subtask: Top Component") && phaseRank("top_components") > curRank) {
                        phase[0] = "top_components";
                        pct[0] = Math.max(pct[0], 55);
                        logger.info("[MAT CLI] Report phase: top_components (line {})", lineCount[0]);
                        sendProgress(emitter, AnalysisProgress.reportLog(filename, pct[0], line,
                                "top_components", "Top Components 리포트 생성 중..."));
                        continue;
                    } else if (line.startsWith("Subtask: Leak Suspects") && phaseRank("suspects") > curRank) {
                        phase[0] = "suspects";
                        pct[0] = Math.max(pct[0], 62);
                        logger.info("[MAT CLI] Report phase: suspects (line {})", lineCount[0]);
                        sendProgress(emitter, AnalysisProgress.reportLog(filename, pct[0], line,
                                "suspects", "Leak Suspects 리포트 생성 중..."));
                        continue;
                    } else if (line.startsWith("Subtask: Single Query") && phaseRank("dominator") > curRank) {
                        phase[0] = "dominator";
                        pct[0] = Math.max(pct[0], 72);
                        logger.info("[MAT CLI] Report phase: dominator (line {})", lineCount[0]);
                        sendProgress(emitter, AnalysisProgress.reportLog(filename, pct[0], line,
                                "dominator", "Dominator Tree 리포트 생성 중..."));
                        continue;
                    }

                    // 현재 단계별 최대 진행률 제한
                    int maxPct;
                    switch (phase[0]) {
                        case "overview":       maxPct = 50; break;
                        case "top_components": maxPct = 62; break;
                        case "suspects":       maxPct = 72; break;
                        case "dominator":      maxPct = 80; break;
                        default:               maxPct = 40; break; // init
                    }
                    int prevPct = pct[0];
                    if (pct[0] < maxPct) pct[0] = Math.min(maxPct, pct[0] + 1);
                    // 진행률이 변경되었거나 50줄마다 한 번씩 전송 (로그 라인 누적용)
                    if (pct[0] != prevPct || lineCount[0] % config.getProgressLogUpdateLines() == 0) {
                        sendProgress(emitter, AnalysisProgress.reportLog(filename, pct[0], line, phase[0], null));
                    }
                }
            } catch (IOException e) {
                logger.warn("MAT output read error: {}", e.getMessage());
            }
        }, "mat-output-reader-" + filename);
        readerThread.setDaemon(true);
        readerThread.start();

        int matTimeout = config.getMatTimeoutMinutes();
        // S4-006: 시간 초과면 트리를 먼저 죽이고 리더는 상한까지만 기다린다(종전엔 무제한 join 이 제한을 무효로 만들었다)
        boolean finished = awaitMatProcess(process, readerThread, TimeUnit.MINUTES.toMillis(matTimeout),
                MAT_READER_DRAIN_MS, "mat-cli " + filename);

        if (!finished) {
            logger.error("[MAT CLI] Process timed out after {} minutes for file: {}", matTimeout, filename);
            throw new com.heapdump.analyzer.util.UserFacingException("MAT CLI가 " + matTimeout + "분 제한 시간을 초과했습니다. "
                    + "힙 덤프 파일이 너무 크거나 시스템 메모리가 부족할 수 있습니다.");
        }

        int exitCode = process.exitValue();
        String matOutput = output.toString();

        if (exitCode != 0) {
            logger.error("[MAT CLI] Exited with code {} for file: {}", exitCode, filename);
            // 출력에서 핵심 에러 메시지 추출
            String errorHint = extractMatErrorHint(matOutput);
            if (!errorHint.isEmpty()) {
                logger.error("[MAT CLI] Error detail: {}", errorHint);
            }
            // MAT CLI 실패 시 즉시 예외 발생 — 잘못된 파일의 분석 성공 방지
            String errorMsg = !errorHint.isEmpty() ? errorHint
                    : "MAT CLI가 오류 코드 " + exitCode + "로 종료되었습니다. 유효한 힙 덤프 파일인지 확인하세요.";
            throw new com.heapdump.analyzer.util.UserFacingException(errorMsg);
        } else {
            logger.info("[MAT CLI] Completed successfully for file: {} (exit=0)", filename);
        }

        // 진단(B-3): 슬롯 대기 vs MAT 서브프로세스 실제 파싱 시간 분리. 가용메모리도 함께 기록.
        long matWallMs = System.currentTimeMillis() - matSpawnStart;
        logger.info("[MAT CLI] 파싱 분리 측정 — 슬롯 대기={}ms, MAT 서브프로세스={}ms, 종료후 가용메모리={}MB, 파일={}",
                slotWaitMs, matWallMs, hostAvailableRamMb(), filename);

        sendProgress(emitter, AnalysisProgress.step(filename, 82,
                "MAT CLI 완료 (exit=" + exitCode + ")"));
        return matOutput;
        } finally {
            // 인터럽트/예외로 빠져나온 경우에도 잔존 MAT 프로세스 방어 종료 (취소·SSE·shutdown 모두 커버)
            // ★ kill 이 실패해도 원래 예외를 삼키거나 matSlots.release() 를 막지 않도록 try/catch 로 격리
            try {
                if (process != null && process.isAlive()) {
                    long kids = killMatProcessTree(process, "mat-cli-finally");
                    logger.warn("[MAT CLI] 취소/중단 감지 — 잔존 MAT 프로세스 강제 종료: {} (pid={}, 자식={}개)",
                            filename, safePid(process), kids);
                }
            } catch (Throwable t) {
                logger.error("[MAT CLI] 방어 종료 중 오류(무시하고 슬롯 반납): {} — {}", filename, msgOf(t));
            } finally {
                activeMatProcesses.remove(procKey, process);
                if (process != null) liveMatProcesses.remove(process);
                matSlots.release();   // 슬롯 반납은 어떤 경우에도 보장 (누수 방지)
            }
        }
    }

    /**
     * 단일 MAT 쿼리를 실행해 `<base>_Query.zip` 을 생성한다 (lazy on-demand 용).
     *
     * MAT batch CLI 가 단일 invocation 내 다중 `org.eclipse.mat.api:query` 보고서를
     * 동일 파일명 (`<base>_Query.zip`) 으로 덮어쓰는 제약 때문에, top 50 사전 추출은
     * 비현실적 → 클릭 시점 endpoint 가 1 회 호출 당 1 쿼리만 실행.
     *
     * 인덱스(.index) 파일이 dataDir 에 이미 있고 hprof 도 같이 있으면 MAT 는
     * 재파싱 없이 곧바로 쿼리 실행 → 보통 2~5s.
     */
    public String runMatSingleQuery(String dumpPath, File workDir, String queryWithArgs, long timeoutSeconds)
            throws IOException, InterruptedException {
        return runMatSingleQuery(dumpPath, workDir, queryWithArgs, timeoutSeconds, java.util.Collections.emptyList());
    }

    /**
     * @param extraOptions MAT 리포트 옵션({@code -key=value}). {@code -command=} 앞에 그대로 삽입된다 —
     *                     ParseHeapDump 는 {@code -key=value} 인자를 모든 리포트 Spec 파라미터로 넣는다
     *                     (예: {@code -derived_data_column=_default_=APPROXIMATE}, {@code -sort_column=#3}).
     */
    public String runMatSingleQuery(String dumpPath, File workDir, String queryWithArgs, long timeoutSeconds,
                                    List<String> extraOptions)
            throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>();
        cmd.add("sh");
        cmd.add(config.getMatCliPath());
        cmd.add(dumpPath);
        if (keepUnreachableObjects) cmd.add("-keep_unreachable_objects");
        if (extraOptions != null) cmd.addAll(extraOptions);
        cmd.add("-command=" + queryWithArgs);
        cmd.add("org.eclipse.mat.api:query");
        logger.info("[MAT Lazy] Query: {} (workDir={})", queryWithArgs, workDir.getName());

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().put("MALLOC_ARENA_MAX", "2");
        pb.directory(workDir);
        pb.redirectErrorStream(true);

        // 메모리 보호: 동시 MAT 한도 게이트(분석/precompute/lazy 공용). 한도 도달 시 슬롯이 빌 때까지 대기.
        if (matSlots.availablePermits() <= 0) {
            logger.info("[MAT Concurrency] '{}' 슬롯 대기 — 동시 MAT 한도({}) 도달", queryWithArgs, matMaxConcurrent);
        }
        Process process = null;                       // finally 참조용 (hoist)
        matSlots.acquire();
        try {
            process = pb.start();
            liveMatProcesses.add(process);            // 앱 종료 때 정리 대상 (S4-006)
            final Process proc = process;             // reader 람다 캡처용 effectively-final
            StringBuilder output = new StringBuilder();
            Thread reader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        output.append(line).append('\n');
                    }
                } catch (IOException e) {
                    logger.debug("[MAT lazy] 출력 읽기 중단(프로세스 종료): {}", e.toString());
                }
            }, "mat-lazy-reader");
            reader.setDaemon(true);
            reader.start();

            // S4-006: 시간 초과면 sh 만이 아니라 MAT 본체(자식)까지 죽인다
            boolean finished = awaitMatProcess(process, reader, TimeUnit.SECONDS.toMillis(timeoutSeconds),
                    1000L, "mat-lazy " + queryWithArgs);

            if (!finished) {
                throw new com.heapdump.analyzer.util.UserFacingException("MAT 쿼리 타임아웃 (" + timeoutSeconds + "s)");
            }
            int exitCode = process.exitValue();
            if (exitCode != 0) {
                logger.warn("[MAT Lazy] Query exited with code {} for '{}'", exitCode, queryWithArgs);
            }
            return output.toString();
        } finally {
            // 인터럽트/중단(precompute executor 종료·요청 스레드 인터럽트) 시 오펀 MAT 방어 종료
            try {
                if (process != null && process.isAlive()) {
                    long kids = killMatProcessTree(process, "mat-lazy-finally");
                    logger.warn("[MAT Lazy] 중단 감지 — 잔존 MAT 프로세스 강제 종료: {} (pid={}, 자식={}개)",
                            queryWithArgs, safePid(process), kids);
                }
            } catch (Throwable t) {
                logger.error("[MAT Lazy] 방어 종료 중 오류(무시하고 슬롯 반납): {} — {}", queryWithArgs, msgOf(t));
            } finally {
                if (process != null) liveMatProcesses.remove(process);
                matSlots.release();
            }
        }
    }

    // ── DB 저장 ───────────────────────────────────────────────────

    public void saveAnalysisToDb(HeapAnalysisResult result) {
        // 전송 로그에서 서버 정보를 자동 조회
        Long serverId = null;
        String serverName = null;
        JvmHeapInfoService.Resolution jvm = null;
        try {
            List<DumpTransferLog> logs = transferLogRepository
                    .findByFilenameAndTransferStatusOrderByCompletedAtDesc(result.getFilename(), "SUCCESS");
            if (!logs.isEmpty()) {
                DumpTransferLog log = logs.get(0);
                serverId = log.getServerId();
                Optional<TargetServer> serverOpt = targetServerRepository.findById(serverId);
                if (serverOpt.isPresent()) {
                    serverName = serverOpt.get().getName();
                }
                // 전송 시 캡처한 JVM 힙 설정을 sysProps·hprof 생성 시각으로 재매칭 (2026-09-11)
                if (jvmHeapInfoService != null) jvm = jvmHeapInfoService.reconcile(log, result);
            }
        } catch (Exception e) {
            logger.debug("[DB] Failed to lookup transfer log for {}: {}", result.getFilename(), e.getMessage());
        }
        saveAnalysisToDb(result, serverId, serverName, null, jvm);
    }

    public void saveAnalysisToDb(HeapAnalysisResult result, Long serverId, String serverName, String uploadedBy) {
        saveAnalysisToDb(result, serverId, serverName, uploadedBy, null);
    }

    /** @param jvm 전송 캡처 재매칭 결과(없으면 null) — manual/selected 는 덮지 않는다(JvmHeapInfoService.apply) */
    public void saveAnalysisToDb(HeapAnalysisResult result, Long serverId, String serverName, String uploadedBy,
                                 JvmHeapInfoService.Resolution jvm) {
        try {
            AnalysisHistoryEntity existing = analysisHistoryRepository.findByFilename(result.getFilename()).orElse(null);
            AnalysisHistoryEntity entity = existing != null ? existing : new AnalysisHistoryEntity();
            // 재분석 식별: 기존 SUCCESS 레코드가 있고 analyzed_at 이 이미 채워져 있으면 보존
            boolean preserveAnalyzedAt = existing != null
                    && "SUCCESS".equals(existing.getStatus())
                    && existing.getAnalyzedAt() != null;
            entity.setFilename(result.getFilename());
            entity.setStatus(result.getAnalysisStatus() != null ? result.getAnalysisStatus().name() : "ERROR");
            entity.setFileSize(result.getFileSize());
            entity.setOriginalFileSize(result.getOriginalFileSize());
            entity.setTotalHeapSize(result.getTotalHeapSize());
            entity.setUsedHeapSize(result.getUsedHeapSize());
            entity.setHeapUsagePercent(result.getHeapUsagePercent());
            entity.setSuspectCount(result.getLeakSuspects() != null ? result.getLeakSuspects().size() : 0);
            entity.setTotalClasses(result.getTotalClasses());
            entity.setTotalObjects(result.getTotalObjects());
            entity.setAnalysisTimeMs(result.getAnalysisTime());
            entity.setCompressed(false);
            entity.setFileDeleted(false);
            entity.setErrorMessage(result.getErrorMessage());
            if (result.getDumpCreationTime() != null) entity.setDumpCreationTime(result.getDumpCreationTime());
            if (serverId != null) entity.setServerId(serverId);
            if (serverName != null) entity.setServerName(serverName);
            if (uploadedBy != null) entity.setUploadedBy(uploadedBy);
            if (jvm != null && jvmHeapInfoService != null) {
                jvmHeapInfoService.apply(entity, jvm);
                if (jvm.matched() && jvmHeapInfoService.mayOverwrite(entity)) {
                    logger.info("[JvmHeap] action=reconcile file={} reason={} xms={} xmx={} flags={}",
                            result.getFilename(), jvm.reason(),
                            com.heapdump.analyzer.util.JvmHeapCapture.formatSizeOrNull(jvm.xms()),
                            com.heapdump.analyzer.util.JvmHeapCapture.formatSizeOrNull(jvm.xmx()), jvm.flags());
                }
            }
            if (!preserveAnalyzedAt) {
                entity.setAnalyzedAt(java.time.LocalDateTime.now());
            }
            analysisHistoryRepository.save(entity);
            logger.info("[DB] Analysis history saved for: {}", result.getFilename());
            // GC 로그 매칭 재평가 훅(2026-09-14) — 먼저 도착한 GC 로그가 이 덤프와 붙을 수 있다. 수신자 예외는 여기로 오지 않는다.
            if (eventPublisher != null) {
                try { eventPublisher.publishEvent(new HeapAnalysisSavedEvent(result.getFilename())); }
                catch (Exception ex) { logger.debug("[GcLog] heap-saved event publish failed: {}", ex.getMessage()); }
            }
        } catch (Exception e) {
            logger.warn("[DB] Failed to save analysis history for {}: {}", result.getFilename(), e.getMessage());
        }
    }

    /** 힙 저장 이벤트 발행기 — 선택 주입(테스트에서 null 허용). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.context.ApplicationEventPublisher eventPublisher;

    /**
     * 업로드 완료 직후 analysis_history 에 NOT_ANALYZED 레코드를 삽입해 ID(순번)를 채번한다.
     * 이후 분석이 실행되면 saveAnalysisToDb() 가 동일 레코드를 findByFilename 으로 찾아 update 한다.
     * 이미 레코드가 존재하면(재업로드 방지 로직 우회 등) 삽입하지 않고 기존 ID 를 유지한다.
     */
    public void saveUploadRecord(String diskFilename, long fileSize, String uploadedBy) {
        // 기록은 목록 이름으로 — X.hprof.gz 를 올리면 목록·분석은 X.hprof 로 부르므로 기록도 그 이름이어야 한 행으로 이어진다.
        // 디스크 이름으로 남기면 분석 기록이 따로 생기고 이 행은 '삭제됨' 유령 행이 된다(2026-09-19, HeapRecordNameMigration 이 기존분 정리)
        String filename = com.heapdump.analyzer.util.FileTypeRules.listingName(diskFilename);
        try {
            if (analysisHistoryRepository.findByFilename(filename).isPresent()) return;
            AnalysisHistoryEntity entity = new AnalysisHistoryEntity();
            entity.setFilename(filename);
            entity.setStatus("NOT_ANALYZED");
            entity.setFileSize(fileSize);
            entity.setFileDeleted(false);
            if (uploadedBy != null) entity.setUploadedBy(uploadedBy);
            analysisHistoryRepository.save(entity);
            logger.info("[DB] Upload record saved (NOT_ANALYZED) for: {}", filename);
        } catch (Exception e) {
            logger.warn("[DB] Failed to save upload record for {}: {}", filename, e.getMessage());
        }
    }

    /**
     * analysis_history 의 server_name(= 덤프 출처 호스트명)을 조회한다.
     * SSH 원격 전송 시 자동 기록되며, 수동 업로드는 null. 미식별/레코드 없으면 빈 문자열.
     */
    public String getAnalysisServerName(String filename) {
        try {
            return analysisHistoryRepository.findByFilename(filename)
                    .map(AnalysisHistoryEntity::getServerName)
                    .filter(s -> s != null && !s.isEmpty())
                    .orElse("");
        } catch (Exception e) {
            logger.debug("[DB] getAnalysisServerName failed for {}: {}", filename, e.getMessage());
            return "";
        }
    }

    /**
     * 호스트명(server_name) 수동 편집 — 주로 수동 업로드 덤프에 사용.
     * 빈 값/null 이면 미지정(null)으로 초기화. server_name 컬럼 길이(100) 초과 시 절단.
     * @return 저장 후 정규화된 호스트명(미지정이면 ""). 레코드 없으면 null.
     */
    @org.springframework.transaction.annotation.Transactional
    public String updateAnalysisServerName(String filename, String hostname) {
        AnalysisHistoryEntity e = analysisHistoryRepository.findByFilename(filename).orElse(null);
        if (e == null) return null;
        String normalized = (hostname == null) ? "" : hostname.trim();
        if (normalized.length() > 100) normalized = normalized.substring(0, 100);
        e.setServerName(normalized.isEmpty() ? null : normalized);
        analysisHistoryRepository.save(e);
        logger.info("[DB] Hostname updated for {}: '{}'", filename, normalized);
        return normalized;
    }

    /**
     * 인스턴스 수동 편집값 조회(컬럼명은 jeus_instance 지만 WebLogic 등 WAS 공용). 미설정/레코드 없으면 빈 문자열.
     * 자동 식별값(System Properties)으로의 폴백은 호출자(컨트롤러)가 처리한다.
     */
    public String getAnalysisJeusInstance(String filename) {
        try {
            return analysisHistoryRepository.findByFilename(filename)
                    .map(AnalysisHistoryEntity::getJeusInstance)
                    .filter(s -> s != null && !s.isEmpty())
                    .orElse("");
        } catch (Exception e) {
            logger.debug("[DB] getAnalysisJeusInstance failed for {}: {}", filename, e.getMessage());
            return "";
        }
    }

    /**
     * 화면에 보이는 인스턴스 — 수동 편집값 우선, 없으면 System Properties
     * ({@code jeus.server.name} → {@code weblogic.Name}, {@link WasInstanceName}).
     * analyze 화면 Instance 칩과 같은 규칙이다(GC 로그 결과의 인스턴스 카드가 이 값을 가져간다). 미식별이면 빈 문자열.
     * 결과가 캐시에 없으면 DB 상세를 한 번 읽는다.
     */
    public String getEffectiveJeusInstance(String filename) {
        String manual = getAnalysisJeusInstance(filename);
        if (!manual.isEmpty()) return manual;
        try {
            HeapAnalysisResult r = getCachedResult(filename);
            java.util.Map<String, String> sysProps = r == null ? null : r.getSystemProperties();
            return WasInstanceName.of(sysProps);
        } catch (Exception e) {
            logger.debug("[DB] getEffectiveJeusInstance failed for {}: {}", filename, e.getMessage());
            return "";
        }
    }

    /** JEUS 도메인(jeus.domain.name) 수동 편집값 조회. 미설정/레코드 없으면 빈 문자열. */
    public String getAnalysisJeusDomain(String filename) {
        try {
            return analysisHistoryRepository.findByFilename(filename)
                    .map(AnalysisHistoryEntity::getJeusDomain)
                    .filter(s -> s != null && !s.isEmpty())
                    .orElse("");
        } catch (Exception e) {
            logger.debug("[DB] getAnalysisJeusDomain failed for {}: {}", filename, e.getMessage());
            return "";
        }
    }

    /**
     * JEUS 인스턴스/도메인 수동 편집 — null 인 필드는 기존값 유지, 빈 문자열이면 초기화(자동값 폴백).
     * 컬럼 길이(100) 초과 시 절단. @return 저장 후 수동값 맵(instance/domain, 미설정이면 ""). 레코드 없으면 null.
     */
    @org.springframework.transaction.annotation.Transactional
    public java.util.Map<String, String> updateAnalysisJeus(String filename, String instance, String domain) {
        AnalysisHistoryEntity e = analysisHistoryRepository.findByFilename(filename).orElse(null);
        if (e == null) return null;
        if (instance != null) {
            String n = instance.trim();
            if (n.length() > 100) n = n.substring(0, 100);
            e.setJeusInstance(n.isEmpty() ? null : n);
        }
        if (domain != null) {
            String n = domain.trim();
            if (n.length() > 100) n = n.substring(0, 100);
            e.setJeusDomain(n.isEmpty() ? null : n);
        }
        analysisHistoryRepository.save(e);
        java.util.Map<String, String> r = new java.util.LinkedHashMap<>();
        r.put("instance", e.getJeusInstance() == null ? "" : e.getJeusInstance());
        r.put("domain", e.getJeusDomain() == null ? "" : e.getJeusDomain());
        logger.info("[DB] JEUS meta updated for {}: instance='{}' domain='{}'",
                filename, r.get("instance"), r.get("domain"));
        return r;
    }

    public AnalysisHistoryRepository getAnalysisHistoryRepository() {
        return analysisHistoryRepository;
    }

    public AiInsightRepository getAiInsightRepository() {
        return aiInsightRepository;
    }

    // ── 디스크 저장 ──────────────────────────────────────────────

    /**
     * 분석 결과 영속화 — 상세 JSON 은 DB(analysis_result_detail), mat.log 는 결과 디렉토리.
     *
     * MAT 산출물(ZIP/.index/.threads)은 lazy 재파싱·Raw Data iframe·MAT lazy 쿼리에서
     * 계속 필요하므로 결과 디렉토리는 그대로 유지된다.
     */
    private void persistResult(HeapAnalysisResult result, File dir) {
        try {
            if (result.getMatLog() != null && !result.getMatLog().isEmpty()) {
                Files.write(Paths.get(dir.getAbsolutePath(), MAT_LOG_FILE),
                        result.getMatLog().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            logger.warn("Failed to save mat.log: {}", e.getMessage());
        }
        saveResultDetailToDb(cloneWithoutLog(result));
    }

    private HeapAnalysisResult cloneWithoutLog(HeapAnalysisResult r) {
        HeapAnalysisResult c = new HeapAnalysisResult();
        c.setFilename(r.getFilename());           c.setFileSize(r.getFileSize());
        c.setLastModified(r.getLastModified());   c.setFormat(r.getFormat());
        c.setTotalHeapSize(r.getTotalHeapSize()); c.setUsedHeapSize(r.getUsedHeapSize());
        c.setFreeHeapSize(r.getFreeHeapSize());   c.setHeapUsagePercent(r.getHeapUsagePercent());
        c.setTopMemoryObjects(r.getTopMemoryObjects());
        c.setLeakSuspects(r.getLeakSuspects());
        c.setTotalClasses(r.getTotalClasses());   c.setTotalObjects(r.getTotalObjects());
        c.setClassLoaderCount(r.getClassLoaderCount()); c.setGcRootCount(r.getGcRootCount());
        c.setAnalysisTime(r.getAnalysisTime());   c.setAnalysisStatus(r.getAnalysisStatus());
        c.setErrorMessage(r.getErrorMessage());
        // dumpCreationTime 누락 시 기동마다 System_Overview ZIP 재파싱이 반복된다 (restoreMissing 조건)
        c.setDumpCreationTime(r.getDumpCreationTime());
        c.setOverviewHtml(r.getOverviewHtml());   c.setTopComponentsHtml(r.getTopComponentsHtml());
        c.setSuspectsHtml(r.getSuspectsHtml());   c.setMatLog(null);
        c.setHistogramHtml(r.getHistogramHtml());
        c.setThreadOverviewHtml(r.getThreadOverviewHtml());
        c.setHistogramEntries(r.getHistogramEntries());
        c.setThreadInfos(r.getThreadInfos());
        c.setTotalHistogramClasses(r.getTotalHistogramClasses());
        c.setSystemProperties(r.getSystemProperties());
        c.setOomDetailMessage(r.getOomDetailMessage());
        c.setOriginalFileSize(r.getOriginalFileSize());
        c.setComponentDetailParsedMap(r.getComponentDetailParsedMap());
        c.setDominatorTreeEntries(r.getDominatorTreeEntries());
        // threadStacksText는 @JsonIgnore이므로 저장하지 않음
        return c;
    }

    // ── 결과 조립 ────────────────────────────────────────────────

    private HeapAnalysisResult buildResult(String filename, File dumpFile,
                                            MatParseResult parsed, String matLog) {
        HeapAnalysisResult r = new HeapAnalysisResult();
        r.setFilename(filename);        r.setFileSize(dumpFile.length());
        r.setLastModified(dumpFile.lastModified());
        r.setFormat(getExtension(filename).toUpperCase());
        r.setMatLog(matLog);
        r.setTotalHeapSize(parsed.getTotalHeapSize());

        // Top Objects의 retained heap 합산으로 실제 사용량 계산
        long topObjTotal = 0;
        if (parsed.getTopMemoryObjects() != null) {
            for (com.heapdump.analyzer.model.MemoryObject obj : parsed.getTopMemoryObjects()) {
                topObjTotal += obj.getTotalSize();
            }
        }

        if (parsed.getTotalHeapSize() > 0 && topObjTotal > 0) {
            // Top Objects 합산이 total보다 작으면 나머지가 Others (free 아님, 미분류 used)
            // MAT GUI 방식: total = "Used heap dump", Top Objects는 그 중 주요 소비자
            r.setUsedHeapSize(topObjTotal);
            r.setFreeHeapSize(parsed.getTotalHeapSize() - topObjTotal);
            r.setHeapUsagePercent(topObjTotal * 100.0 / parsed.getTotalHeapSize());
        } else {
            r.setUsedHeapSize(parsed.getUsedHeapSize());
            r.setFreeHeapSize(parsed.getFreeHeapSize());
            if (parsed.getTotalHeapSize() > 0)
                r.setHeapUsagePercent(parsed.getUsedHeapSize() * 100.0 / parsed.getTotalHeapSize());
        }
        r.setTopMemoryObjects(parsed.getTopMemoryObjects());
        r.setLeakSuspects(parsed.getLeakSuspects());
        r.setTotalClasses(parsed.getTotalClasses());
        r.setTotalObjects(parsed.getTotalObjects());
        r.setClassLoaderCount(parsed.getClassLoaderCount());
        r.setGcRootCount(parsed.getGcRootCount());
        r.setDumpCreationTime(parseDumpCreationTime(parsed.getDumpDate(), parsed.getDumpTime()));
        r.setOverviewHtml(parsed.getOverviewHtml());
        r.setTopComponentsHtml(parsed.getTopComponentsHtml());
        r.setSuspectsHtml(parsed.getSuspectsHtml());
        r.setComponentDetailHtmlMap(parsed.getComponentDetailHtmlMap());
        r.setComponentDetailParsedMap(parsed.getComponentDetailParsedMap());
        r.setHistogramHtml(parsed.getHistogramHtml());
        r.setThreadOverviewHtml(parsed.getThreadOverviewHtml());
        r.setHistogramEntries(parsed.getHistogramEntries());
        r.setThreadInfos(parsed.getThreadInfos());
        r.setTotalHistogramClasses(parsed.getTotalHistogramClasses());
        r.setDominatorTreeEntries(parsed.getDominatorTreeEntries());

        // .threads 파일 로드
        loadThreadStacksText(r);

        return r;
    }

    // ── 경로 / 유틸리티 ──────────────────────────────────────────

    /**
     * MAT System Overview 의 Date("2026. 5. 29.")와 Time("오후 6시 18분 53초 GMT+9")을
     * "2026-05-29 18:18:53" 형태로 조합한다. 파싱 실패 시 원본 문자열을 그대로 이어 붙인다.
     */
    private static String parseDumpCreationTime(String date, String time) {
        if (date == null && time == null) return null;

        String parsedDate = null;
        if (date != null) {
            try {
                // "2026. 5. 29." → ["2026", "5", "29"]
                String[] parts = date.replaceAll("\\.$", "").split("\\.\\s*");
                if (parts.length == 3) {
                    int y = Integer.parseInt(parts[0].trim());
                    int m = Integer.parseInt(parts[1].trim());
                    int d = Integer.parseInt(parts[2].trim());
                    parsedDate = String.format("%04d-%02d-%02d", y, m, d);
                }
            } catch (Exception e) {
                logger.debug("[Parser] 덤프 생성 날짜 파싱 실패 — 원문 표시: {}", date);
            }
            if (parsedDate == null) parsedDate = date.trim();
        }

        String parsedTime = null;
        if (time != null) {
            try {
                boolean pm = time.contains("오후");
                Matcher m = Pattern.compile("(\\d+)시\\s*(\\d+)분\\s*(\\d+)초").matcher(time);
                if (m.find()) {
                    int h   = Integer.parseInt(m.group(1));
                    int min = Integer.parseInt(m.group(2));
                    int sec = Integer.parseInt(m.group(3));
                    if (pm && h != 12) h += 12;
                    else if (!pm && h == 12) h = 0;
                    parsedTime = String.format("%02d:%02d:%02d", h, min, sec);
                }
            } catch (Exception e) {
                logger.debug("[Parser] 덤프 생성 시각 파싱 실패 — 원문 표시: {}", time);
            }
            if (parsedTime == null) parsedTime = time.trim();
        }

        if (parsedDate != null && parsedTime != null) return parsedDate + " " + parsedTime;
        return parsedDate != null ? parsedDate : parsedTime;
    }

    public File resultDirectoryPublic(String filename) {
        return fileMgmt.resultDirectory(filename);
    }

    /** 컨트롤러에서 임시 디렉토리 정리 시 사용 (내부 deleteDirectoryRecursively 위임). */
    public void deleteDirectoryPublic(File dir) {
        deleteDirectoryRecursively(dir);
    }

    // ── Dominator Refs lazy/precompute 공용 헬퍼 ────────────────────────────────

    /** 덤프 파일명에서 확장자(.hprof/.bin/.dump[.gz])를 제거한 base 이름. */
    public String dumpBaseName(String safe) {
        return safe.replaceAll("\\.(hprof|bin|dump)(\\.gz)?$", "");
    }

    /**
     * MAT lazy 쿼리용 원본 hprof 확보: dumpfiles > tmp > .gz(1회 해제) 순.
     * .gz 만 있으면 tmp/{base}.hprof 로 해제하고 그 경로를 반환(이후 lazy 클릭이 재사용).
     * 못 찾으면 null.
     */
    public File resolveSourceHprof(String safe) throws IOException {
        String base = dumpBaseName(safe);
        String dumpfiles = config.getHeapDumpDirectory() + File.separator + "dumpfiles";
        File original = new File(dumpfiles, safe);
        if (original.exists()) return original;
        File tmpHprof = new File(config.getHeapDumpDirectory() + File.separator + TMP_DIR_NAME, base + ".hprof");
        if (tmpHprof.exists() && tmpHprof.length() > 0) return tmpHprof;
        File gz = new File(dumpfiles, safe + ".gz");
        if (gz.exists()) {
            logger.info("[MAT Lazy] Decompressing {} → {} (1-time)", gz.getName(), tmpHprof.getName());
            decompressGzTo(gz, tmpHprof);
            return tmpHprof;
        }
        return null;
    }

    /**
     * precompute 전용 hprof 확보. 분석의 공유 작업본(tmp/{base}.hprof)은 분석 finally 가 곧 삭제하므로
     * precompute 가 그것을 symlink 하면 도중에 dangling 되어 MAT 가 exit 13 으로 실패한다(레이스).
     * 따라서 압축 원본이 있으면 그대로(안정), .gz 만 있으면 **precompute 전용 경로**로 해제해 격리한다.
     * 반환된 전용 해제본은 호출자가 사용 후 삭제한다(원본/공유 tmp 는 삭제 금지).
     */
    public File resolveSourceHprofIsolated(String safe) throws IOException {
        String dumpfiles = config.getHeapDumpDirectory() + File.separator + "dumpfiles";
        File original = new File(dumpfiles, safe);
        if (original.exists()) return original; // 압축 비활성 — 원본 안정적, 삭제 안 함
        String base = dumpBaseName(safe);
        File gz = new File(dumpfiles, safe + ".gz");
        if (gz.exists()) {
            // 공유 tmp/{base}.hprof 와 분리된 전용 경로(분석 cleanup·lazy 와 충돌 없음)
            File priv = new File(config.getHeapDumpDirectory() + File.separator + TMP_DIR_NAME,
                                 base + ".precompute.hprof");
            logger.info("[DomRefs] precompute 전용 해제 {} → {}", gz.getName(), priv.getName());
            decompressGzTo(gz, priv);
            return priv;
        }
        return null;
    }

    private void decompressGzTo(File gz, File dest) throws IOException {
        if (dest.getParentFile() != null && !dest.getParentFile().exists()) dest.getParentFile().mkdirs();
        try (GZIPInputStream gis = new GZIPInputStream(Files.newInputStream(gz.toPath()));
             OutputStream os = Files.newOutputStream(dest.toPath())) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = gis.read(buf)) != -1) os.write(buf, 0, n);
        }
    }

    /**
     * lazy 워킹 디렉토리에 data/{base}/ 의 index/threads + 원본 hprof 를 연결한다.
     * index/threads 는 symlink(플래그 OFF 또는 실패 시 copy 폴백), hprof 는 항상 symlink 우선.
     * 매 클릭 수 GB copy 를 제거하는 핵심 최적화. 반환값은 워킹 디렉토리의 {base}.hprof.
     */
    public File linkMatInputs(File workDir, File resultDir, File sourceHprof, String base) throws IOException {
        if (!workDir.exists()) workDir.mkdirs();
        boolean symlinkIndex = config.isDominatorRefsSymlinkIndex();
        File[] idxFiles = resultDir.listFiles((d, n) ->
                n.startsWith(base + ".") && (n.endsWith(".index") || n.endsWith(".threads")));
        long oldestIndexMtime = Long.MAX_VALUE;
        if (idxFiles != null) {
            for (File f : idxFiles) {
                linkOrCopy(f, new File(workDir, f.getName()), symlinkIndex);
                if (f.getName().endsWith(".index")) {
                    oldestIndexMtime = Math.min(oldestIndexMtime, f.lastModified());
                }
            }
        }
        File workHprof = new File(workDir, base + ".hprof");
        linkOrCopy(sourceHprof, workHprof, true);
        alignHprofMtimeToIndex(sourceHprof, oldestIndexMtime);
        return workHprof;
    }

    /**
     * MAT reparse 방지: MAT 는 hprof 의 mtime 이 index 파일보다 최신이면 "newer than index" 로 판단해
     * 전체 힙(수십만~백만 객체)을 재파싱한다. .gz 1회 해제본은 해제 시각(=현재)이 mtime 이라 항상
     * index 보다 최신 → lazy/precompute 매 호출이 30~60초 reparse(또는 symlink 인덱스 쓰기 충돌로 exit 13).
     * hprof mtime 을 index 보다 오래되게 맞추면 MAT 가 기존 인덱스를 재사용(reopen, ~4초)한다.
     * 이미 index 보다 오래된 원본(dumpfiles)은 조건 미충족 → 손대지 않음.
     */
    private void alignHprofMtimeToIndex(File hprof, long oldestIndexMtime) {
        if (oldestIndexMtime == Long.MAX_VALUE || hprof == null || !hprof.exists()) return;
        if (hprof.lastModified() <= oldestIndexMtime) return; // 이미 인덱스보다 오래됨 — reparse 안 됨
        long target = Math.max(1000L, oldestIndexMtime - 60_000L);
        if (hprof.setLastModified(target)) {
            logger.info("[MAT Lazy] hprof mtime 을 index 이전으로 조정 — reparse 방지: {}", hprof.getName());
        } else {
            logger.warn("[MAT Lazy] hprof mtime 조정 실패(권한?) — reparse 발생 가능: {}", hprof.getName());
        }
    }

    private void linkOrCopy(File src, File dest, boolean preferSymlink) throws IOException {
        if (dest.exists()) return;
        if (preferSymlink) {
            try {
                Files.createSymbolicLink(dest.toPath(), src.toPath());
                return;
            } catch (IOException | UnsupportedOperationException e) {
                logger.warn("[MAT Lazy] symlink 실패, copy 폴백: {} ({})", dest.getName(), e.getMessage());
            }
        }
        Files.copy(src.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }

    // ── Dominator Refs 사전계산 + 사이드카 영속화 ───────────────────────────────

    /** 분석 완료 직후 호출. 백그라운드(직렬)로 Top-N refs 를 사이드카에 사전계산. */
    /**
     * Dominator Refs 사전계산 진행 상태 (파일명 → 상태). UI 표시 전용.
     *
     * <p>사전계산은 재분석 직후 백그라운드로 수십 초~수 분 MAT 를 도는데, 화면에는 아무 표시가
     * 없어 사용자가 "무엇이 진행 중인지" 알 수 없었다. analyze 페이지가 폴링해 스피너·경과 시간을
     * 띄우고 완료 시 총 소요 시간을 보여주기 위한 상태다.
     *
     * <p>메모리 보관 — 재기동하면 사라지지만 사전계산 자체도 재기동 시 다시 돌지 않으므로 무해하다
     * (상태 없음 = 표시 없음). 파일당 1건이라 크기 부담도 없다.
     */
    public static class DomRefPrecomputeStatus {
        /** queued | running | done | skipped | failed */
        public volatile String state = "queued";
        public volatile int total;          // 계산 대상 개수 (min(topN, entries))
        public volatile int done;           // 완료 개수
        public volatile long startedAt;     // epoch ms
        public volatile long finishedAt;    // epoch ms (0 = 진행 중)
        public volatile String message;     // skipped/failed 사유
        /** 시간 예산 초과로 남은 항목을 계산하지 못하고 중단됐는가 (done &lt; total 인 정상 종료) */
        public volatile boolean budgetExceeded;
        /** 예산 값(초) — UI 가 "180초 예산 내 29/30" 처럼 안내하기 위해 */
        public volatile long budgetSeconds;
    }

    private final Map<String, DomRefPrecomputeStatus> domRefPrecomputeStatus = new ConcurrentHashMap<>();

    /** 사전계산 진행 상태 조회 (없으면 null). */
    public DomRefPrecomputeStatus getDomRefPrecomputeStatus(String safe) {
        return domRefPrecomputeStatus.get(safe);
    }

    private DomRefPrecomputeStatus precomputeStatusFor(String safe) {
        return domRefPrecomputeStatus.computeIfAbsent(safe, k -> new DomRefPrecomputeStatus());
    }

    private void finishPrecomputeStatus(String safe, String state, String message) {
        DomRefPrecomputeStatus st = precomputeStatusFor(safe);
        st.state = state;
        st.message = message;
        st.finishedAt = System.currentTimeMillis();
    }

    public void precomputeDominatorRefsAsync(String safe) {
        if (!config.isDominatorRefsPrecompute()) return;
        try {
            // 제출 즉시 queued 로 표시 — 페이지가 executor 대기 구간도 진행 중으로 인식하게 한다
            DomRefPrecomputeStatus st = precomputeStatusFor(safe);
            st.state = "queued";
            st.total = 0;
            st.done = 0;
            st.startedAt = System.currentTimeMillis();
            st.finishedAt = 0;
            st.message = null;
            st.budgetExceeded = false;
            st.budgetSeconds = 0;

            domRefPrecomputeExecutor.submit(() -> {
                try {
                    doPrecomputeDominatorRefs(safe);
                } catch (Exception e) {
                    logger.warn("[DomRefs] precompute failed for {}: {}", safe,
                            e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
                    finishPrecomputeStatus(safe, "failed", PublicErrors.only(logger, "사전 계산에 실패했습니다", e));
                }
            });
        } catch (RejectedExecutionException e) {
            logger.debug("[DomRefs] precompute submit rejected for {}", safe);
            finishPrecomputeStatus(safe, "skipped", "실행 큐 거부");
        }
    }

    private void doPrecomputeDominatorRefs(String safe) throws Exception {
        long start    = System.currentTimeMillis();
        long budgetMs = Math.max(10L, config.getDominatorRefsPrecomputeBudgetSeconds()) * 1000L;
        int  topN     = Math.max(1, config.getDominatorRefsPrecomputeTopN());
        int  cap      = Math.max(1, config.getDominatorRefsPrecomputeCap());

        DomRefPrecomputeStatus status = precomputeStatusFor(safe);

        HeapAnalysisResult r = getCachedResult(safe);
        if (r == null || r.getDominatorTreeEntries() == null || r.getDominatorTreeEntries().isEmpty()) {
            finishPrecomputeStatus(safe, "skipped", "Dominator Tree 항목 없음");
            return;
        }

        File resultDir = resultDirectory(safe);
        if (!resultDir.exists()) {
            finishPrecomputeStatus(safe, "skipped", "결과 디렉토리 없음");
            return;
        }
        if (dominatorRefsRepository.existsByFilename(safe)) {
            logger.info("[DomRefs] refs already present in DB for {}, skip precompute", safe);
            finishPrecomputeStatus(safe, "skipped", "이미 사전계산됨");
            return;
        }

        // 분석 finally 가 삭제하는 공유 tmp 대신 격리된 전용 hprof 사용(레이스→exit 13 방지)
        File sourceHprof = resolveSourceHprofIsolated(safe);
        if (sourceHprof == null) {
            logger.warn("[DomRefs] precompute skipped — hprof not found for {}", safe);
            finishPrecomputeStatus(safe, "skipped", "원본 hprof 없음");
            return;
        }
        // 전용 해제본(.precompute.hprof)만 사후 삭제 대상. 압축 원본(dumpfiles)은 보존.
        File privateHprof = sourceHprof.getName().endsWith(".precompute.hprof") ? sourceHprof : null;
        String base = dumpBaseName(safe);
        File workDir = new File(resultDir, ".precompute_" + System.currentTimeMillis());
        File workHprof;
        try {
            workHprof = linkMatInputs(workDir, resultDir, sourceHprof, base);
        } catch (Exception e) {
            logger.warn("[DomRefs] precompute work dir setup failed for {}: {}", safe, e.getMessage());
            deleteDirectoryRecursively(workDir);
            if (privateHprof != null) privateHprof.delete();
            finishPrecomputeStatus(safe, "failed", "작업 디렉토리 준비 실패");
            return;
        }

        Map<String, Object> refsMap = new LinkedHashMap<>();
        int done = 0;
        try {
            List<com.heapdump.analyzer.model.DominatorTreeEntry> entries = r.getDominatorTreeEntries();
            int limit = Math.min(topN, entries.size());
            status.total = limit;
            status.state = "running";
            File zip = new File(workDir, base + "_Query.zip");
            for (int i = 0; i < limit; i++) {
                if (System.currentTimeMillis() - start > budgetMs) {
                    logger.info("[DomRefs] precompute budget({}s) exceeded for {} after {} entries",
                            config.getDominatorRefsPrecomputeBudgetSeconds(), safe, done);
                    // 정상 종료지만 전량 계산은 아니다 — UI 가 "완료" 로 오인하지 않도록 표시
                    status.budgetExceeded = true;
                    status.budgetSeconds = config.getDominatorRefsPrecomputeBudgetSeconds();
                    break;
                }
                com.heapdump.analyzer.model.DominatorTreeEntry e = entries.get(i);
                String addr = e.getObjectAddress();
                if (addr == null || !addr.matches("0x[0-9a-fA-F]+")) continue;

                // 동시성/메모리 보호는 runMatSingleQuery 내부의 동적 matSlots 게이트가 담당한다.
                // 저용량 호스트(슬롯 1)에서는 분석 MAT 가 슬롯을 점유하는 동안 아래 쿼리가 대기(양보)하고,
                // 고용량 호스트(슬롯 N)에서는 MAT -Xmx 한도 내에서 분석과 동시 실행된다.
                List<com.heapdump.analyzer.model.DominatorRefEntry> incoming = Collections.emptyList();
                List<com.heapdump.analyzer.model.DominatorRefEntry> outgoing = Collections.emptyList();
                try {
                    runMatSingleQuery(workHprof.getAbsolutePath(), workDir, "path2gc " + addr, 90L);
                    if (zip.exists()) { incoming = parser.parseRefZipPath2gc(zip, cap); zip.delete(); }
                } catch (Exception qe) {
                    logger.debug("[DomRefs] path2gc failed for {} addr {}: {}", safe, addr, qe.getMessage());
                }
                try {
                    runMatSingleQuery(workHprof.getAbsolutePath(), workDir, "show_retained_set " + addr, 90L);
                    if (zip.exists()) { outgoing = parser.parseRefZipRetained(zip, cap); zip.delete(); }
                } catch (Exception qe) {
                    logger.debug("[DomRefs] show_retained_set failed for {} addr {}: {}", safe, addr, qe.getMessage());
                }
                Map<String, Object> one = new LinkedHashMap<>();
                one.put("incoming", incoming);
                one.put("outgoing", outgoing);
                refsMap.put(addr, one);
                done++;
                status.done = done;
            }
        } finally {
            deleteDirectoryRecursively(workDir);
            if (privateHprof != null && privateHprof.exists() && privateHprof.delete()) {
                logger.debug("[DomRefs] precompute 전용 해제본 삭제: {}", privateHprof.getName());
            }
        }

        // 안전장치: 모든 항목이 incoming/outgoing 둘 다 빈 목록이면 MAT 쿼리 전반 실패(예: reparse/exit 13)
        // 신호 → 저장하지 않는다. 전부-빈 refs 는 reconnect 시 정상 동작하는 lazy 경로를 가려서
        // "참조 없음" 으로 잘못 표시되는 회귀를 유발하므로, 차라리 lazy 폴백을 유지한다.
        if (!refsMap.isEmpty() && !hasAnyRefData(refsMap)) {
            logger.warn("[DomRefs] precompute produced only empty refs for {} ({} entries) — skip save (lazy 폴백 유지)",
                    safe, done);
            finishPrecomputeStatus(safe, "skipped", "유효한 참조를 얻지 못함 (조회 시 재시도)");
            return;
        }

        Map<String, Object> refsData = new LinkedHashMap<>();
        refsData.put("version", 1);
        refsData.put("generatedAt", java.time.LocalDateTime.now().toString());
        refsData.put("topN", topN);
        refsData.put("capPerList", cap);
        refsData.put("refs", refsMap);
        saveDominatorRefsToDb(safe, refsData, refsMap.size());
        domRefSidecarCache.remove(safe); // 다음 조회 시 새로 로드
        finishPrecomputeStatus(safe, "done", null);
        logger.info("[DomRefs] precompute done for {}: {} entries in {}ms",
                safe, done, System.currentTimeMillis() - start);
    }

    /**
     * refs 맵에 실제 데이터가 하나라도 있는지. 전부-빈이면 MAT 쿼리 전반 실패 신호다.
     *
     * <p>전부-빈 결과를 저장하면 정상 동작하는 lazy 경로를 가려 UI 에 "참조 없음" 으로
     * 잘못 표시되는 회귀가 발생한다 (CLAUDE.md 함정 24). 저장 측 최후 방어선.
     */
    static boolean hasAnyRefData(Map<String, Object> refsMap) {
        if (refsMap == null || refsMap.isEmpty()) return false;
        for (Object v : refsMap.values()) {
            if (!(v instanceof Map)) continue;
            Map<?, ?> m = (Map<?, ?>) v;
            Object in  = m.get("incoming");
            Object out = m.get("outgoing");
            if (in instanceof List && !((List<?>) in).isEmpty())  return true;
            if (out instanceof List && !((List<?>) out).isEmpty()) return true;
        }
        return false;
    }

    private void saveDominatorRefsToDb(String safe, Map<String, Object> refsData, int addressCount) {
        try {
            String json = objectMapper.writeValueAsString(refsData);
            DominatorRefsEntity e = dominatorRefsRepository.findByFilename(safe)
                    .orElseGet(DominatorRefsEntity::new);
            e.setFilename(safe);
            e.setRefsJson(json);
            e.setAddressCount(addressCount);
            dominatorRefsRepository.save(e);
            logger.info("[DB] Dominator refs saved for {} ({} addresses, {} chars)",
                    safe, addressCount, json.length());
        } catch (Exception ex) {
            logger.warn("[DB] Failed to save dominator refs for {}: {}", safe,
                    ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
        }
    }

    private void deleteDominatorRefsFromDb(String filename) {
        try {
            dominatorRefsRepository.deleteByFilename(filename);
        } catch (Exception e) {
            logger.warn("[DB] Failed to delete dominator refs for {}: {}", filename, e.getMessage());
        }
    }

    /**
     * 사이드카에서 특정 주소의 incoming/outgoing 반환 (사전계산 HIT 시 MAT 호출 0회).
     * 없으면 null → 호출자가 lazy 경로로 폴백. 파일별 파싱 결과는 메모리 캐시.
     */
    public Map<String, List<com.heapdump.analyzer.model.DominatorRefEntry>> getPrecomputedRefs(String safe, String address) {
        Map<String, Map<String, List<com.heapdump.analyzer.model.DominatorRefEntry>>> all =
                domRefSidecarCache.computeIfAbsent(safe, this::loadDominatorRefsSidecar);
        if (all == null || all.isEmpty()) return null;
        return all.get(address);
    }

    private Map<String, Map<String, List<com.heapdump.analyzer.model.DominatorRefEntry>>> loadDominatorRefsSidecar(String safe) {
        String refsJson = dominatorRefsRepository.findByFilename(safe)
                .map(DominatorRefsEntity::getRefsJson).orElse(null);
        if (refsJson == null) return null; // computeIfAbsent: null → 미저장(다음 호출 재시도)
        try {
            tools.jackson.databind.JsonNode root = objectMapper.readTree(refsJson);
            tools.jackson.databind.JsonNode refs = root.get("refs");
            if (refs == null || !refs.isObject()) return Collections.emptyMap();
            tools.jackson.core.type.TypeReference<List<com.heapdump.analyzer.model.DominatorRefEntry>> listType =
                    new tools.jackson.core.type.TypeReference<List<com.heapdump.analyzer.model.DominatorRefEntry>>() {};
            Map<String, Map<String, List<com.heapdump.analyzer.model.DominatorRefEntry>>> out = new HashMap<>();
            Iterator<Map.Entry<String, tools.jackson.databind.JsonNode>> it = refs.properties().iterator();
            boolean anyData = false;
            while (it.hasNext()) {
                Map.Entry<String, tools.jackson.databind.JsonNode> en = it.next();
                tools.jackson.databind.JsonNode node = en.getValue();
                List<com.heapdump.analyzer.model.DominatorRefEntry> in =
                        node.has("incoming") ? objectMapper.convertValue(node.get("incoming"), listType) : null;
                List<com.heapdump.analyzer.model.DominatorRefEntry> outv =
                        node.has("outgoing") ? objectMapper.convertValue(node.get("outgoing"), listType) : null;
                if ((in != null && !in.isEmpty()) || (outv != null && !outv.isEmpty())) anyData = true;
                Map<String, List<com.heapdump.analyzer.model.DominatorRefEntry>> m = new HashMap<>();
                m.put("incoming", in != null ? in : Collections.emptyList());
                m.put("outgoing", outv != null ? outv : Collections.emptyList());
                out.put(en.getKey(), m);
            }
            // 자가 치유: 구버전이 남긴 전부-빈 사이드카(예: reparse 실패로 생성)는 무효 취급 → lazy 폴백.
            // 빈 사이드카가 정상 lazy 데이터를 가리는 회귀를 런타임에서 차단(수동 삭제 불필요).
            if (!out.isEmpty() && !anyData) {
                logger.warn("[DomRefs] refs for {} is all-empty — 무효 처리, lazy 폴백", safe);
                return Collections.emptyMap();
            }
            logger.info("[DomRefs] refs loaded from DB for {}: {} addresses", safe, out.size());
            return out;
        } catch (Exception e) {
            logger.warn("[DomRefs] refs load failed for {}: {}", safe, e.getMessage());
            return Collections.emptyMap();
        }
    }

    private File resultDirectory(String filename) {
        return fileMgmt.resultDirectory(filename);
    }

    /**
     * 지정된 reportType에 해당하는 MAT 리포트 ZIP 파일을 찾아 반환합니다.
     * @param reportType "overview" | "top_components" | "suspects"
     */
    public File findReportZip(String filename, String reportType) {
        String safe = new File(filename).getName();
        File resultDir = resultDirectory(safe);
        if (!resultDir.exists()) return null;
        return parser.findReportZip(resultDir.getAbsolutePath(), stripExtension(safe), reportType);
    }

    public boolean hasReportZip(String filename, String reportType) {
        return findReportZip(filename, reportType) != null;
    }

    /**
     * SSE 진행 전송. 진행 상황은 항상 Observer 캐시(lastProgressCache/logCache)에 먼저 기록되므로
     * emitter 가 죽어도(페이지 이탈) 재진입/관찰 경로에서 진행 상황을 계속 볼 수 있다.
     * 클라이언트 disconnect 로 전송이 실패하면 해당 emitter 를 deadEmitters 에 담아 이후 전송만 스킵하고
     * 분석 스레드는 인터럽트하지 않는다 → 백그라운드로 계속 진행. (명시적 취소는 cancelAnalysis 로만.)
     */
    private void sendProgress(SseEmitter emitter, AnalysisProgress progress) {
        // 명시적 취소(cancelAnalysis → cancel(true)) 시에만 인터럽트되므로 조기 종료.
        if (Thread.currentThread().isInterrupted()) return;

        // ── Observer 캐시 업데이트 (ALREADY_ANALYZING은 실제 진행 상황이 아니므로 제외) ──
        if (progress.getStatus() != AnalysisProgress.Status.ALREADY_ANALYZING
                && progress.getFilename() != null) {
            // 재진입 경과시간 이어보기: 실제 분석 시작 시각을 파일별 1회 기록 후 진행 객체에 스탬프.
            // (QUEUED 는 아직 시작 전이므로 미기록 → 클라이언트 타이머 미시작. COMPLETED/ERROR 는 정리.)
            AnalysisProgress.Status st = progress.getStatus();
            String fn = progress.getFilename();
            if (st == AnalysisProgress.Status.RUNNING || st == AnalysisProgress.Status.PARSING) {
                Long startTs = analysisStartEpoch.computeIfAbsent(fn, k -> System.currentTimeMillis());
                progress.setStartEpochMs(startTs);
            } else if (st == AnalysisProgress.Status.COMPLETED || st == AnalysisProgress.Status.ERROR) {
                analysisStartEpoch.remove(fn);
            }
            progress.setServerNowMs(System.currentTimeMillis());
            lastProgressCache.put(fn, progress);
            if (progress.getLogLine() != null) {
                java.util.concurrent.ConcurrentLinkedDeque<String> deque =
                        logCache.computeIfAbsent(progress.getFilename(),
                                k -> new java.util.concurrent.ConcurrentLinkedDeque<>());
                deque.addLast(progress.getLogLine());
                while (deque.size() > LOG_CACHE_MAX) deque.pollFirst();
            }
        }

        // 이미 죽은 emitter 로는 전송 시도하지 않음 (캐시는 위에서 이미 갱신됨)
        if (emitter == null || deadEmitters.contains(emitter)) return;

        try {
            emitter.send(SseEmitter.event().name("progress")
                    .data(objectMapper.writeValueAsString(progress)));
        } catch (Exception e) {
            // SSE 전송 실패 = 클라이언트 disconnect. 분석은 백그라운드로 계속 진행, 전송만 중단.
            deadEmitters.add(emitter);
            logger.info("[SSE] Client disconnected ({}), analysis continues in background", e.getClass().getSimpleName());
        }
    }

    /** MAT 리포트 단계의 순서. 진행률 역행 방지용 — 같은 또는 더 뒤 단계 전환 시도는 무시한다. */
    private static int phaseRank(String phase) {
        if (phase == null) return -1;
        switch (phase) {
            case "init":           return 0;
            case "overview":       return 1;
            case "top_components": return 2;
            case "suspects":       return 3;
            case "dominator":      return 4;
            default:               return -1;
        }
    }

    private void compressDumpFile(File dumpFile) {
        fileMgmt.compressDumpFile(dumpFile);
    }

    private void decompressDumpFile(File gzFile, File destFile) throws IOException {
        fileMgmt.decompressDumpFile(gzFile, destFile);
    }

    private boolean isValidHeapDumpFile(String name) {
        return fileMgmt.isValidHeapDumpFile(name);
    }

    private String stripExtension(String name) {
        return fileMgmt.stripExtension(name);
    }

    /** 컨트롤러 등 외부에서 파일명 확장자 제거에 사용 */
    public String stripExtensionPublic(String name) {
        return fileMgmt.stripExtension(name);
    }

    private String getExtension(String name) {
        return fileMgmt.getExtension(name);
    }

    private void moveZipsToResultDir(String base, File resultDir) {
        // MAT CLI가 tmp에서 실행되므로 tmp + 루트 모두 탐색
        java.util.function.BiPredicate<File, String> zipFilter = (d, n) -> {
            String lower = n.toLowerCase();
            return lower.endsWith(".zip") && lower.contains(base.toLowerCase());
        };
        List<File> allZips = new ArrayList<>();
        for (File searchDir : new File[]{ tmpDirectory(), new File(config.getHeapDumpDirectory()) }) {
            File[] found = searchDir.listFiles((d, n) -> zipFilter.test(d, n));
            if (found != null) Collections.addAll(allZips, found);
        }
        if (allZips.isEmpty()) {
            logger.warn("[ZIP Move] No ZIPs found for base='{}'", base);
            return;
        }
        for (File zip : allZips) {
            File dest = new File(resultDir, zip.getName());
            try {
                Files.move(zip.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
                logger.info("[ZIP Move] Moved: {} → {}", zip.getName(), resultDir.getName());
            } catch (IOException e) {
                try {
                    Files.copy(zip.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException ex) {
                    logger.error("[ZIP Move] Failed: {}", ex.getMessage());
                }
            }
        }
    }

    /**
     * MAT 인덱스 파일(.index)과 .threads 파일을 결과 디렉토리로 이동.
     * 분석 완료 후 상위 디렉토리를 깨끗하게 유지한다.
     */
    private void moveArtifactsToResultDir(String base, String safe, File resultDir) {
        // MAT CLI가 tmp에서 실행되므로 tmp + 루트 모두 탐색
        List<File> allArtifacts = new ArrayList<>();
        for (File searchDir : new File[]{ tmpDirectory(), new File(config.getHeapDumpDirectory()) }) {
            File[] found = searchDir.listFiles((d, n) ->
                    n.startsWith(base + ".") && !n.equals(safe)
                    && (n.endsWith(".index") || n.endsWith(".threads")));
            if (found != null) Collections.addAll(allArtifacts, found);
        }
        if (allArtifacts.isEmpty()) return;
        int moved = 0;
        for (File f : allArtifacts) {
            File dest = new File(resultDir, f.getName());
            try {
                Files.move(f.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
                moved++;
            } catch (IOException e) {
                logger.warn("[Artifact Move] Failed to move {}: {}", f.getName(), e.getMessage());
            }
        }
        if (moved > 0) {
            logger.info("[Artifact Move] Moved {} index/threads files → {}", moved, resultDir.getName());
        }
    }

    private String formatSize(long bytes) {
        if (bytes < 1048576)         return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1073741824L)     return String.format("%.1f MB", bytes / (1024.0 * 1024));
        return String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }

    /**
     * MAT CLI 출력에서 핵심 에러 힌트를 추출합니다.
     * OutOfMemoryError, SnapshotException, 권한 오류 등 주요 패턴을 감지합니다.
     */
    /**
     * MAT 실패 출력 → 한국어 안내. 패턴·문구는 {@link MatErrorHint} 가 소유한다
     * (같은 상수를 RAG 지식 색인도 읽어 화면 문구와 답변 용어를 일치시킨다).
     */
    private String extractMatErrorHint(String matOutput) {
        if (matOutput == null || matOutput.isEmpty()) return "";

        String lower = matOutput.toLowerCase();
        MatErrorHint hint = MatErrorHint.match(lower);
        if (hint != null) return hint.hint();

        if (lower.contains("exception") || lower.contains("error")) {
            // 알려진 패턴에 안 걸리면 마지막 Exception/Error 라인을 그대로 보여준다.
            String[] lines = matOutput.split("\n");
            for (int i = lines.length - 1; i >= 0; i--) {
                String line = lines[i].trim();
                if (line.toLowerCase().contains("exception") || line.toLowerCase().contains("error")) {
                    if (line.length() > 200) line = line.substring(0, 200) + "...";
                    return line;
                }
            }
        }
        return "";
    }
}
