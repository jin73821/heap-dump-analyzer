package com.heapdump.analyzer.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;

import jakarta.annotation.PostConstruct;
import java.io.File;
import java.io.IOException;
import java.nio.file.*;

/**
 * Heap Dump Analyzer 설정
 *
 * application.properties 또는 환경 변수로 재정의 가능:
 *   heapdump.directory=/opt/genspark/webapp_dump/data/heapdumps
 *   mat.cli.path=/opt/genspark/webapp_dump/bin/mat/ParseHeapDump.sh
 *   mat.keep.unreachable.objects=true
 */
@Configuration
public class HeapDumpConfig {

    private static final Logger logger = LoggerFactory.getLogger(HeapDumpConfig.class);

    /** 힙 덤프 파일 저장 디렉토리 */
    @Value("${heapdump.directory:/opt/genspark/webapp_dump/data/heapdumps}")
    private String heapDumpDirectory;

    /** MAT CLI 스크립트 경로 */
    @Value("${mat.cli.path:/opt/genspark/webapp_dump/bin/mat/ParseHeapDump.sh}")
    private String matCliPath;

    /**
     * MAT CLI -keep_unreachable_objects 옵션
     * true 설정 시 GC Root에서 도달 불가능한 객체도 분석에 포함합니다.
     * 힙 덤프 파일 크기와 MAT 표시 힙 크기가 크게 차이날 때 사용합니다.
     */
    @Value("${mat.keep.unreachable.objects:false}")
    private boolean keepUnreachableObjects;

    /** MAT CLI 실행 타임아웃 (분) */
    @Value("${mat.timeout.minutes:30}")
    private int matTimeoutMinutes;

    /** SSE Emitter 타임아웃 (분) — MAT 타임아웃보다 길어야 함 */
    @Value("${sse.emitter.timeout.minutes:35}")
    private int sseEmitterTimeoutMinutes;

    /**
     * 대시보드 Recent Files 표시 개수(2026-12-05 런타임 설정화 — 그전에는 키만 있고 대시보드가 5 를 하드코딩했다).
     * 허용값 5|10|15|20 ({@code HeapDumpAnalyzerService.RECENT_FILES_ALLOWED}). 런타임 변경은
     * {@code HeapDumpAnalyzerService.setDashboardHistoryMaxDisplay()} 경유(settings.json·application.properties 왕복).
     */
    @Value("${dashboard.history.max-display:5}")
    private volatile int dashboardHistoryMaxDisplay;

    /** 디스크 경고 사용률 임계값 (%) */
    @Value("${disk.warning.usage-percent:90}")
    private int diskWarningUsagePercent;

    /** 디스크 최소 여유 공간 경고 임계값 (MB) */
    @Value("${disk.warning.free-space-mb:500}")
    private long diskWarningFreeSpaceMb;

    /** 분석 결과 페이지 Top Memory Objects 최대 표시 수 */
    @Value("${analysis.top-objects.max-display:10}")
    private int topObjectsMaxDisplay;

    /** MAT 로그 에러 시 최대 표시 길이 (문자 수) */
    @Value("${analysis.mat-log.max-display-chars:5000}")
    private int matLogMaxDisplayChars;

    /** MAT 진행률 로그 업데이트 빈도 (줄 단위) */
    @Value("${analysis.progress.log-update-lines:50}")
    private int progressLogUpdateLines;

    /** 분석 스레드 풀 core 크기 (최소 3 권장: 분석1 + MAT리더1 + 대기1) */
    @Value("${analysis.thread-pool.core-size:3}")
    private int threadPoolCoreSize;

    /** 분석 스레드 풀 max 크기 */
    @Value("${analysis.thread-pool.max-size:5}")
    private int threadPoolMaxSize;

    /** 분석 스레드 풀 큐 용량 */
    @Value("${analysis.thread-pool.queue-capacity:12}")
    private int threadPoolQueueCapacity;

    /** 분석 완료 후 원본 gzip 압축 여부 */
    @Value("${analysis.compress-after-analysis:true}")
    private boolean compressAfterAnalysis;

    /** Dominator Tree Top 50 객체의 inbound/outbound 참조 사전 추출 여부 (2-pass MAT) */
    @Value("${mat.dominator-refs.enabled:true}")
    private boolean dominatorRefsEnabled;
    public boolean isDominatorRefsEnabled() { return dominatorRefsEnabled; }

    /**
     * 동시 실행 가능한 MAT 프로세스 수. 0(기본)=자동 산정(호스트 RAM / 앱 -Xmx / MAT -Xmx / CPU 기반).
     * >0 이면 그 값으로 고정. 분석·precompute·lazy 의 MAT spawn 전체에 적용되는 글로벌 한도.
     */
    @Value("${mat.max-concurrent-processes:0}")
    private int matMaxConcurrentProcesses;
    public int getMatMaxConcurrentProcesses() { return matMaxConcurrentProcesses; }

    /** 분석 완료 후 백그라운드로 Top-N 객체 refs 를 DB(analysis_dominator_refs)에 사전계산 */
    @Value("${mat.dominator-refs.precompute:true}")
    private boolean dominatorRefsPrecompute;
    public boolean isDominatorRefsPrecompute() { return dominatorRefsPrecompute; }

    /** 사전계산 대상 Top-N 객체 수 (retained 상위) */
    @Value("${mat.dominator-refs.precompute.top-n:30}")
    private int dominatorRefsPrecomputeTopN;
    public int getDominatorRefsPrecomputeTopN() { return dominatorRefsPrecomputeTopN; }

    /** 사전계산 incoming/outgoing 각 목록 항목 상한 */
    @Value("${mat.dominator-refs.precompute.cap-per-list:50}")
    private int dominatorRefsPrecomputeCap;
    public int getDominatorRefsPrecomputeCap() { return dominatorRefsPrecomputeCap; }

    /**
     * 사전계산 시간 예산(초). 초과 시 부분 저장 후 중단(나머지는 클릭 시 lazy 조회).
     * 항목당 MAT 쿼리 2회(path2gc + show_retained_set)로 약 6초 → top-n 30 이면 190초 이상 필요.
     * 런타임 변경은 {@code HeapDumpAnalyzerService.setDominatorRefsPrecomputeBudgetSeconds()} 경유
     * (settings.json 영속화 부수효과 — CLAUDE.md 설정 영속화 단일 책임).
     */
    @Value("${mat.dominator-refs.precompute.budget-seconds:300}")
    private volatile long dominatorRefsPrecomputeBudgetSeconds;
    public long getDominatorRefsPrecomputeBudgetSeconds() { return dominatorRefsPrecomputeBudgetSeconds; }
    public void setDominatorRefsPrecomputeBudgetSeconds(long v) { this.dominatorRefsPrecomputeBudgetSeconds = v; }

    /**
     * 화면 자동 갱신 주기(초) — 대시보드·현황판 부분 갱신, 배너 System Status, 알림 벨(배지·말풍선)이 공유한다.
     * 허용값 10|30|60. Analysis Queue 의 5초 폴링은 여기에 묶이지 않는다.
     * 런타임 변경은 {@code HeapDumpAnalyzerService.setUiRefreshIntervalSec()} 경유(settings.json 영속화 부수효과).
     * 클라이언트에는 {@code UiRefreshModelAdvice} → 배너의 {@code window.UI_REFRESH_SECONDS} 로 내려간다.
     */
    @Value("${ui.refresh.interval-sec:60}")
    private volatile int uiRefreshIntervalSec;
    public int  getUiRefreshIntervalSec()      { return uiRefreshIntervalSec; }
    public void setUiRefreshIntervalSec(int v) { this.uiRefreshIntervalSec = v; }

    /** lazy/사전계산 워킹 디렉토리에 .index 를 symlink 연결 (false=copy, 안전 폴백) */
    @Value("${mat.dominator-refs.symlink-index:true}")
    private boolean dominatorRefsSymlinkIndex;
    public boolean isDominatorRefsSymlinkIndex() { return dominatorRefsSymlinkIndex; }

    /**
     * 분석 파이프라인에서 MAT {@code histogram} 단독 쿼리(query.xml limit 500)로 Class Histogram 을
     * 500행으로 확장 (false = Overview 리포트의 25행 유지). 런타임 변경 대상 아님(settings.json 미영속).
     */
    @Value("${mat.histogram.wide-query.enabled:true}")
    private boolean histogramWideQueryEnabled;
    public boolean isHistogramWideQueryEnabled() { return histogramWideQueryEnabled; }

    /** SSH/SCP 로컬 실행 계정 (runuser 로 전환). 비어있으면 현재 프로세스 계정 */
    @Value("${remote.ssh.local-user:}")
    private String sshLocalUser;
    public String getSshLocalUser() { return sshLocalUser; }

    /** SCP 임시 저장 경로 */
    @Value("${remote.scp.temp-dir:/tmp}")
    private String scpTempDir;
    public String getScpTempDir() { return scpTempDir; }

    /** 원격 서버 덤프 자동 스캔 주기 (초) */
    @Value("${remote.scan.interval-sec:60}")
    private int remoteScanIntervalSec;
    public int getRemoteScanIntervalSec() { return remoteScanIntervalSec; }

    // ── LLM 분석 설정 ──────────────────────────────────────────
    @Value("${llm.enabled:false}")
    private boolean llmEnabled;
    @Value("${llm.provider:claude}")
    private String llmProvider;
    @Value("${llm.api.url:https://api.anthropic.com/v1/messages}")
    private String llmApiUrl;
    @Value("${llm.model:claude-sonnet-5}")
    private String llmModel;
    @Value("${llm.api.key:}")
    private String llmApiKey;
    @Value("${llm.max-input-tokens:8000}")
    private int llmMaxInputTokens;
    @Value("${llm.max-output-tokens:4000}")
    private int llmMaxOutputTokens;
    @Value("${llm.timeout.connect-seconds:60}")
    private int llmTimeoutConnectSeconds;
    @Value("${llm.timeout.read-seconds:120}")
    private int llmTimeoutReadSeconds;
    @Value("${llm.ssl.verify:true}")
    private boolean llmSslVerify;

    // ── LLM 호출량 제한 (사용자별, 0 = 무제한) ────────────────
    @Value("${llm.ratelimit.enabled:true}")
    private boolean llmRateLimitEnabled;
    @Value("${llm.ratelimit.per-second:2}")
    private int llmRateLimitPerSecond;
    @Value("${llm.ratelimit.per-minute:20}")
    private int llmRateLimitPerMinute;
    @Value("${llm.ratelimit.per-day:500}")
    private int llmRateLimitPerDay;
    @Value("${llm.ratelimit.concurrent:3}")
    private int llmRateLimitConcurrent;

    // ── LLM Guard (AI 입·출력 민감정보 탐지, 2026-11-26) — 함정 40: 5곳 동기화 ──
    @Value("${llm.guard.input-check.enabled:true}")
    private boolean llmGuardInputCheckEnabled;
    @Value("${llm.guard.output-mask.enabled:true}")
    private boolean llmGuardOutputMaskEnabled;
    @Value("${llm.guard.output-instruction.enabled:true}")
    private boolean llmGuardOutputInstructionEnabled;

    // ── Prompt Security (사내 PS 연동, 2026-12-21) — 함정 40: 5곳 동기화 ──
    @Value("${prompt-security.enabled:false}")
    private boolean promptSecurityEnabled;
    /** properties 전용 — 3-hook 에 넣지 않는다(함정 150). */
    @Value("${prompt-security.mode:DETECT}")
    private String promptSecurityMode;
    @Value("${prompt-security.protect-url:http://apnortheast.prompt.security:8000/api/protect}")
    private String promptSecurityProtectUrl;
    @Value("${prompt-security.file-url:http://apnortheast.prompt.security:8000/api/sanitizeFile}")
    private String promptSecurityFileUrl;
    /** ENC(...) 그대로 받는다 — 복호화는 PromptSecurityService(SecretValue)가 한다. */
    @Value("${prompt-security.app-id:}")
    private String promptSecurityAppId;
    @Value("${prompt-security.check.prompt:true}")
    private boolean promptSecurityCheckPrompt;
    @Value("${prompt-security.check.response:true}")
    private boolean promptSecurityCheckResponse;
    @Value("${prompt-security.check.file:true}")
    private boolean promptSecurityCheckFile;
    @Value("${prompt-security.fail-open:true}")
    private boolean promptSecurityFailOpen;
    @Value("${prompt-security.timeout.connect-seconds:3}")
    private int promptSecurityConnectTimeoutSeconds;
    @Value("${prompt-security.timeout.read-seconds:10}")
    private int promptSecurityReadTimeoutSeconds;
    @Value("${prompt-security.file.max-wait-seconds:180}")
    private int promptSecurityFileMaxWaitSeconds;
    @Value("${prompt-security.file.policy-name:}")
    private String promptSecurityFilePolicyName;
    @Value("${prompt-security.ssl.verify:true}")
    private boolean promptSecuritySslVerify;

    // ── RAG (Elasticsearch) 설정 ─────────────────────────────
    @Value("${rag.enabled:false}")
    private boolean ragEnabled;
    @Value("${rag.elasticsearch.url:}")
    private String ragElasticsearchUrl;
    @Value("${rag.elasticsearch.auth-type:none}")
    private String ragAuthType;
    @Value("${rag.elasticsearch.username:}")
    private String ragUsername;
    @Value("${rag.elasticsearch.password:}")
    private String ragPassword;
    @Value("${rag.elasticsearch.api-key:}")
    private String ragApiKey;
    @Value("${rag.elasticsearch.index:}")
    private String ragIndex;
    @Value("${rag.elasticsearch.ssl-verify:true}")
    private boolean ragSslVerify;
    @Value("${rag.search.mode:keyword}")
    private String ragSearchMode;
    @Value("${rag.search.text-field:content}")
    private String ragTextField;
    @Value("${rag.search.top-k:3}")
    private int ragTopK;
    @Value("${rag.search.min-score:0.0}")
    private double ragMinScore;
    @Value("${rag.search.timeout-seconds:10}")
    private int ragTimeoutSeconds;

    // Phase 2: semantic-server (ES inference)
    @Value("${rag.search.semantic.query-type:text_expansion}")
    private String ragSemanticQueryType;
    @Value("${rag.search.semantic.model-id:.elser_model_2}")
    private String ragSemanticModelId;
    @Value("${rag.search.semantic.tokens-field:ml.tokens}")
    private String ragSemanticTokensField;
    @Value("${rag.search.semantic.semantic-field:}")
    private String ragSemanticField;

    // Phase 2: semantic-client (앱측 임베딩)
    @Value("${rag.embedding.provider:openai}")
    private String ragEmbeddingProvider;
    @Value("${rag.embedding.api.url:https://api.openai.com/v1/embeddings}")
    private String ragEmbeddingApiUrl;
    @Value("${rag.embedding.api.key:}")
    private String ragEmbeddingApiKey;
    @Value("${rag.embedding.model:text-embedding-3-small}")
    private String ragEmbeddingModel;
    @Value("${rag.embedding.dimension:1536}")
    private int ragEmbeddingDimension;
    @Value("${rag.embedding.timeout-seconds:15}")
    private int ragEmbeddingTimeoutSeconds;
    @Value("${rag.search.knn.vector-field:embedding}")
    private String ragKnnVectorField;
    @Value("${rag.search.knn.num-candidates:50}")
    private int ragKnnNumCandidates;

    @Value("${rag.chunking.enabled:true}")
    private boolean ragChunkingEnabled;
    @Value("${rag.chunking.strategy:fixed}")
    private String ragChunkingStrategy;
    @Value("${rag.chunking.size:800}")
    private int ragChunkingSize;
    @Value("${rag.chunking.overlap:120}")
    private int ragChunkingOverlap;
    @Value("${rag.chunking.max-chunks-per-doc:3}")
    private int ragChunkingMaxChunksPerDoc;
    @Value("${rag.chunking.max-total-chars:6000}")
    private int ragChunkingMaxTotalChars;

    // ── Phase 3 — Chroma 벡터 DB (searchMode=chroma) ────────────
    // ⚠ 여기 @Value 를 빠뜨리면 RagConfigService.init() 이 아무것도 시드하지 못해
    //   재기동 시 application.properties 왕복이 통째로 죽는다. 설정 동기화 지점은
    //   applyFromSettings/collectSettings/collectApplicationProperties 3곳이 아니라
    //   여기와 init() 을 포함해 5곳이다.
    @Value("${rag.chroma.url:http://127.0.0.1:8000}")
    private String ragChromaUrl;
    @Value("${rag.chroma.api-path:/api/v2}")
    private String ragChromaApiPath;
    @Value("${rag.chroma.tenant:default_tenant}")
    private String ragChromaTenant;
    @Value("${rag.chroma.database:default_database}")
    private String ragChromaDatabase;
    @Value("${rag.chroma.collection:heap-knowledge-base}")
    private String ragChromaCollection;
    @Value("${rag.chroma.auth-type:none}")
    private String ragChromaAuthType;
    @Value("${rag.chroma.token:}")
    private String ragChromaToken;
    @Value("${rag.chroma.space:cosine}")
    private String ragChromaSpace;
    @Value("${rag.chroma.timeout-seconds:15}")
    private int ragChromaTimeoutSeconds;
    @Value("${rag.chroma.ssl-verify:true}")
    private boolean ragChromaSslVerify;

    // ── 로그인 2차인증 설정 ─────────────────────────────────────
    @Value("${security.two-factor.mode:off}")
    private String twoFactorMode;
    @Value("${security.two-factor.admin-policy:enforce_no_lock}")
    private String twoFactorAdminPolicy;
    @Value("${security.sso.endpoint-url:}")
    private String ssoEndpointUrl;
    @Value("${security.sso.client-id:}")
    private String ssoClientId;
    @Value("${security.sso.client-secret:}")
    private String ssoClientSecret;
    @Value("${security.sso.redirect-uri:}")
    private String ssoRedirectUri;

    // ── 비밀번호 만료 정책 ──────────────────────────────────────
    /** 비밀번호 만료 기간(일). 0 이하 = 만료 미적용(비활성) */
    @Value("${security.password.expiry-days:0}")
    private int passwordExpiryDays;
    /** 관리자(ADMIN) 계정 만료 예외 여부. true = 관리자는 만료 없음 */
    @Value("${security.password.expiry-admin-exempt:true}")
    private boolean passwordExpiryAdminExempt;

    // ── 비밀번호 반복 실패 계정 잠금 정책 (AccountLockPolicyConfigService 시드) ──

    @Value("${security.password.lockout-enabled:false}")
    private boolean accountLockoutEnabled;

    @Value("${security.password.lockout-threshold:10}")
    private int accountLockoutThreshold;

    @Value("${security.password.lockout-admin-exempt:true}")
    private boolean accountLockoutAdminExempt;

    // ── 클라이언트 IP — 프록시 IP 사용 ON/OFF (ClientIpConfigService 시드, 2026-12-12 v2.7.13) ──

    /** true = 등록한 프록시에서 온 요청의 X-Forwarded-For 등으로 실제 접속 IP 를 기록. 기본 false = 직접 연결 주소 */
    @Value("${security.proxy-ip.enabled:false}")
    private boolean proxyIpEnabled;

    /** 프록시 IP 목록 — 쉼표로 구분한 IP 또는 CIDR */
    @Value("${security.proxy-ip.addresses:}")
    private String proxyIpAddresses;

    // ── 동시 로그인 제한 ON/OFF (ConcurrentLoginConfigService 시드, 2026-12-14 S2-006 후속) ──

    /** true = 계정당 세션 1개 — 새로 로그인하면 그 계정의 다른 세션을 끊는다. 기본 false = 제한 없음 */
    @Value("${security.session.concurrent-login-limit:false}")
    private boolean concurrentLoginLimit;

    // ── 코어 덤프 설정 ──────────────────────────────────────────
    @Value("${coredump.directory:/opt/genspark/webapp_dump/data/coredumps}")
    private String coreDumpDirectory;

    @Value("${gdb.cli.path:gdb}")
    private String gdbCliPath;

    @Value("${coredump.timeout.minutes:10}")
    private int coreDumpTimeoutMinutes;

    /**
     * 코어 덤프 소스 보기가 여는 디렉토리(쉼표 구분, 절대경로) — 보안 조사 S3-004. @Value 전용(화면 설정 없음).
     * 업로드한 코어·실행 파일의 디버그 정보({@code #line})가 프레임 위치를 정하므로, 이 루트 밖은 열지 않는다.
     */
    @Value("${coredump.source.allowed-roots:" + DEFAULT_CORE_SOURCE_ROOTS + "}")
    private String coreDumpSourceAllowedRoots;

    public static final String DEFAULT_CORE_SOURCE_ROOTS = "/usr/src,/usr/include,/usr/local/src,/usr/local/include";

    // ── sosreport 설정 (2026-12-23) — @Value 전용: 런타임 변경 없음(threaddump.* 와 같은 정책, 5-place 미적용) ──
    @Value("${sosreport.directory:/opt/genspark/webapp_dump/data/sosreports}")
    private String sosReportDirectory;

    /** 업로드 상한(압축본 바이트). 기본 2GB. */
    @Value("${sosreport.max-file-bytes:2147483648}")
    private long sosReportMaxFileBytes;

    /** 분석 중 해제 총량 상한. 넘으면 분석 실패(EXTRACT_LIMIT). */
    @Value("${sosreport.extract.max-bytes:2147483648}")
    private long sosReportExtractMaxBytes;

    @Value("${sosreport.extract.max-entries:200000}")
    private int sosReportExtractMaxEntries;

    /** 파일 하나의 상한 — 넘는 파일은 건너뛰고 소견(SOS_INCOMPLETE)에 적는다. */
    @Value("${sosreport.extract.max-file-bytes:67108864}")
    private long sosReportExtractMaxFileBytes;

    /** 해제 전 남아 있어야 하는 여유 공간. */
    @Value("${sosreport.extract.min-free-bytes:1073741824}")
    private long sosReportExtractMinFreeBytes;

    /** xz 해제 메모리 상한(KiB). 운영 힙이 512MB 라 기본 96MB. */
    @Value("${sosreport.extract.xz-memory-kb:98304}")
    private int sosReportXzMemoryKb;

    @Value("${sosreport.analysis.timeout-minutes:10}")
    private int sosReportAnalysisTimeoutMinutes;

    /** xsos(외부 도구) 개요 — 없거나 실패해도 분석은 성공한다. */
    @Value("${sosreport.xsos.enabled:true}")
    private boolean sosReportXsosEnabled;

    @Value("${sosreport.xsos.path:/opt/genspark/webapp_dump/bin/xsos}")
    private String sosReportXsosPath;
    /** xsos 격리 실행 도구(bubblewrap). 없으면 xsos 를 돌리지 않는다 — xsos 가 sosreport 안의 파일을 실행하기 때문(함정 143). */
    @Value("${sosreport.xsos.bwrap-path:/usr/bin/bwrap}")
    private String sosReportXsosBwrapPath;

    /** xsos 에 넘길 옵션(공백 구분). 비우면 xsos 기본 출력. 설치한 xsos 의 {@code --help} 로 확인해 정한다. */
    @Value("${sosreport.xsos.args:-x -a}")
    private String sosReportXsosArgs;

    @Value("${sosreport.xsos.timeout-seconds:120}")
    private int sosReportXsosTimeoutSeconds;

    /** 원문 보기 한 조각(바이트). */
    @Value("${sosreport.view.chunk-bytes:524288}")
    private int sosReportViewChunkBytes;

    @Value("${sosreport.search.max-hits:500}")
    private int sosReportSearchMaxHits;

    @Value("${sosreport.search.timeout-seconds:60}")
    private int sosReportSearchTimeoutSeconds;

    // ── 스레드 덤프 설정 (2026-11-26) — @Value 전용: 런타임 변경 없음(gclog.* 와 같은 정책, 5-place 미적용) ──
    @Value("${threaddump.directory:/opt/genspark/webapp_dump/data/threaddumps}")
    private String threadDumpDirectory;

    /** 업로드·분석 상한(바이트, gz 는 해제 후 기준). 기본 1GB. */
    @Value("${threaddump.max-file-bytes:1073741824}")
    private long threadDumpMaxFileBytes;

    /** 한 줄 상한(문자). 넘는 부분은 잘라 내고 센다. */
    @Value("${threaddump.max-line-chars:4096}")
    private int threadDumpMaxLineChars;

    /** 스냅샷 하나에서 읽는 스레드 상한. 넘는 스레드는 건너뛰고 센다. */
    @Value("${threaddump.max-threads-per-snapshot:20000}")
    private int threadDumpMaxThreadsPerSnapshot;

    /** 한 파일에서 분석하는 스냅샷 상한. 넘으면 마지막 N개만 남긴다. */
    @Value("${threaddump.max-snapshots:30}")
    private int threadDumpMaxSnapshots;

    @Value("${threaddump.analysis.timeout-minutes:10}")
    private int threadDumpAnalysisTimeoutMinutes;

    /** 힙 덤프 연결 후보 — 덤프 시각이 스냅샷 구간에서 이만큼(분) 안이면 '시각 일치' 점수를 준다(자동 연결은 하지 않는다). */
    @Value("${threaddump.match.tolerance-min:10}")
    private int threadDumpMatchToleranceMin;

    // ── GC 로그 설정 (2026-09-14) — @Value 전용: 런타임 변경 없음(coredump.directory 와 같은 정책, 5-place 미적용) ──
    @Value("${gclog.directory:/opt/genspark/webapp_dump/data/gclogs}")
    private String gcLogDirectory;

    /** 분석 상한(바이트, gz 는 해제 후 기준). 기본 2GB. */
    @Value("${gclog.max-file-bytes:2147483648}")
    private long gcLogMaxFileBytes;

    /** 줄 길이 상한(초과분 절단). */
    @Value("${gclog.max-line-chars:4096}")
    private int gcLogMaxLineChars;

    /** 분석 작업 최대 시간(분). 초과 시 ERROR. */
    @Value("${gclog.analysis.timeout-minutes:10}")
    private int gcLogAnalysisTimeoutMinutes;

    /** 덤프 생성 시각 ↔ 로그 시간 범위 매칭 허용 오차(분). */
    @Value("${gclog.match.tolerance-min:10}")
    private int gcLogMatchToleranceMin;

    /** 업로드 직후 연속 회전본 자동 묶기(2026-09-21). 끄면 판정만 하고 묶지 않는다. */
    @Value("${gclog.group.enabled:true}")
    private boolean gcLogGroupEnabled;

    /**
     * 조각이 겹쳐도 같은 묶음으로 볼 최대 초. 겹침은 <b>다른 JVM 의 로그가 섞였다</b>는 강한 신호라 작게 잡는다
     * — 회전 시 마지막 flush 와 새 파일 첫 줄의 시계 흔들림만 허용한다.
     */
    @Value("${gclog.group.max-overlap-seconds:60}")
    private long gcLogGroupMaxOverlapSeconds;

    /**
     * 조각 사이 허용 공백(분). ⚠ <b>넉넉해야 한다</b> — 회전 = JVM 재기동인 환경에서는 파일 사이에 정지 시간이
     * 실제로 들어간다(함정 60). 30분 같은 값을 잡으면 정상 회전 세트가 조각마다 따로 놀게 된다.
     */
    @Value("${gclog.group.max-gap-minutes:720}")
    private long gcLogGroupMaxGapMinutes;

    /**
     * gz 조각의 끝 시각을 얻으려 스트리밍 해제할 최대 <b>압축</b> 크기(바이트). 넘으면 끝 시각을 미상으로 두고
     * 그 경계에서 묶음을 끊는다(안전측) — 평문은 꼬리만 읽으므로 이 상한과 무관하다.
     */
    @Value("${gclog.group.gz-tail-max-bytes:67108864}")
    private long gcLogGroupGzTailMaxBytes;

    /** MAT CLI 유효성 상태 (init 후 설정) */
    private boolean matCliReady;
    private String  matCliStatusMessage;

    /** GDB CLI 유효성 상태 (init 후 설정) */
    private boolean gdbCliReady;
    private String  gdbCliStatusMessage;

    @PostConstruct
    public void init() {
        logger.info("========================================");
        logger.info(" Heap Dump Analyzer — Configuration Init");
        logger.info("========================================");

        // ── 1. 힙 덤프 디렉토리 검증 ──────────────────────────
        initHeapDumpDirectory();

        // ── 2. 코어 덤프 디렉토리 초기화 ──────────────────────
        initCoreDumpDirectory();

        // ── 2-1. GC 로그 디렉토리 초기화 ──────────────────────
        initGcLogDirectory();

        // ── 2-2. 스레드 덤프 디렉토리 초기화 ──────────────────
        initThreadDumpDirectory();
        initSosReportDirectory();

        // ── 3. MAT CLI 검증 ───────────────────────────────────
        validateMatCli();

        // ── 4. GDB CLI 검증 ───────────────────────────────────
        validateGdbCli();

        // ── 5. 스레드 풀 설정 검증 ─────────────────────────────
        validateThreadPoolConfig();

        // ── 6. 설정 값 로깅 ───────────────────────────────────
        logger.info("[Config] keep_unreachable_objects: {}", keepUnreachableObjects);
        logger.info("========================================");
    }

    private void initCoreDumpDirectory() {
        logger.info("[Config] Core dump directory: {}", coreDumpDirectory);
        try {
            for (String sub : new String[]{"", "dumpfiles", "data", "tmp", "sysroots"}) {
                Path p = sub.isEmpty() ? Paths.get(coreDumpDirectory)
                                       : Paths.get(coreDumpDirectory, sub);
                if (!Files.exists(p)) {
                    Files.createDirectories(p);
                    logger.info("[Config] Created core dump directory: {}", p);
                }
            }
            File dir = new File(coreDumpDirectory);
            if (!dir.canWrite()) {
                logger.warn("[Config] Core dump directory is NOT writable: {}", coreDumpDirectory);
            } else {
                logger.info("[Config] Core dump directory OK (writable)");
            }
        } catch (IOException e) {
            logger.error("[Config] Failed to create core dump directory: {} — {}", coreDumpDirectory, e.getMessage());
        }
    }

    private void initGcLogDirectory() {
        logger.info("[Config] GC log directory: {}", gcLogDirectory);
        try {
            for (String sub : new String[]{"", "dumpfiles", "data", "tmp"}) {
                Path p = sub.isEmpty() ? Paths.get(gcLogDirectory) : Paths.get(gcLogDirectory, sub);
                if (!Files.exists(p)) {
                    Files.createDirectories(p);
                    logger.info("[Config] Created GC log directory: {}", p);
                }
            }
            if (!new File(gcLogDirectory).canWrite()) {
                logger.warn("[Config] GC log directory is NOT writable: {}", gcLogDirectory);
            }
        } catch (IOException e) {
            logger.error("[Config] Failed to create GC log directory: {} — {}", gcLogDirectory, e.getMessage());
        }
    }

    private void initSosReportDirectory() {
        logger.info("[Config] sosreport directory: {}", sosReportDirectory);
        try {
            for (String sub : new String[]{"", "dumpfiles", "tmp"}) {
                Path p = sub.isEmpty() ? Paths.get(sosReportDirectory) : Paths.get(sosReportDirectory, sub);
                if (!Files.exists(p)) {
                    Files.createDirectories(p);
                    logger.info("[Config] Created sosreport directory: {}", p);
                }
            }
            if (!new File(sosReportDirectory).canWrite()) {
                logger.warn("[Config] sosreport directory is NOT writable: {}", sosReportDirectory);
            }
        } catch (IOException e) {
            logger.error("[Config] Failed to create sosreport directory: {} — {}", sosReportDirectory, e.getMessage());
        }
    }

    private void initThreadDumpDirectory() {
        logger.info("[Config] Thread dump directory: {}", threadDumpDirectory);
        try {
            for (String sub : new String[]{"", "dumpfiles", "tmp"}) {
                Path p = sub.isEmpty() ? Paths.get(threadDumpDirectory) : Paths.get(threadDumpDirectory, sub);
                if (!Files.exists(p)) {
                    Files.createDirectories(p);
                    logger.info("[Config] Created thread dump directory: {}", p);
                }
            }
            if (!new File(threadDumpDirectory).canWrite()) {
                logger.warn("[Config] Thread dump directory is NOT writable: {}", threadDumpDirectory);
            }
        } catch (IOException e) {
            logger.error("[Config] Failed to create thread dump directory: {} — {}", threadDumpDirectory, e.getMessage());
        }
    }

    private void validateGdbCli() {
        logger.info("[Config] GDB CLI path: {}", gdbCliPath);
        // PATH 기반 gdb 탐색 (기본값 "gdb" 처리)
        File gdbFile = new File(gdbCliPath);
        if (!gdbFile.isAbsolute()) {
            // PATH 환경 변수에서 탐색 — 기동 검증용 which 실행
            try {
                Process p = new ProcessBuilder("which", gdbCliPath)
                        .redirectErrorStream(true).start();
                p.waitFor();
                String found = new String(p.getInputStream().readAllBytes()).trim();
                if (found.isEmpty() || p.exitValue() != 0) {
                    gdbCliReady = false;
                    gdbCliStatusMessage = "GDB not found in PATH: " + gdbCliPath;
                    logger.warn("[Config] GDB CLI STATUS: NOT FOUND in PATH — 코어 덤프 분석 비활성화");
                    return;
                }
                gdbCliPath = found;
                logger.info("[Config] GDB found at: {}", gdbCliPath);
            } catch (Exception e) {
                gdbCliReady = false;
                gdbCliStatusMessage = "GDB path check failed: " + e.getMessage();
                logger.warn("[Config] GDB CLI STATUS: CHECK FAILED — {}", e.getMessage());
                return;
            }
        }

        File f = new File(gdbCliPath);
        if (!f.exists() || !f.isFile()) {
            gdbCliReady = false;
            gdbCliStatusMessage = "GDB not found at: " + gdbCliPath;
            logger.warn("[Config] GDB CLI STATUS: NOT FOUND at {}", gdbCliPath);
            return;
        }
        if (!f.canExecute()) {
            gdbCliReady = false;
            gdbCliStatusMessage = "GDB not executable: " + gdbCliPath;
            logger.warn("[Config] GDB CLI STATUS: NOT EXECUTABLE — {}", gdbCliPath);
            return;
        }
        gdbCliReady = true;
        gdbCliStatusMessage = "Ready";
        logger.info("[Config] GDB CLI STATUS: READY — {}", gdbCliPath);
    }

    private void initHeapDumpDirectory() {
        logger.info("[Config] Heap dump directory: {}", heapDumpDirectory);
        try {
            Path path = Paths.get(heapDumpDirectory);
            if (!Files.exists(path)) {
                Files.createDirectories(path);
                logger.info("[Config] Created heap dump directory: {}", heapDumpDirectory);
            }

            // 쓰기 권한 확인
            File dir = path.toFile();
            if (!dir.canWrite()) {
                logger.error("[Config] Heap dump directory is NOT writable: {}", heapDumpDirectory);
                logger.error("[Config] → 업로드 및 분석 결과 저장이 불가합니다. 디렉토리 권한을 확인하세요.");
            } else {
                // 디스크 여유 공간 확인
                long freeSpace = dir.getUsableSpace();
                long freeSpaceMB = freeSpace / (1024 * 1024);
                if (freeSpaceMB < diskWarningFreeSpaceMb) {
                    logger.warn("[Config] Heap dump directory free space is low: {} MB — 최소 {} MB 이상 권장", freeSpaceMB, diskWarningFreeSpaceMb);
                } else {
                    logger.info("[Config] Heap dump directory OK (writable, free: {} MB)", freeSpaceMB);
                }
            }
            // data 디렉토리 생성 (분석 결과 영속 저장)
            Path dataPath = Paths.get(heapDumpDirectory, "data");
            if (!Files.exists(dataPath)) {
                Files.createDirectories(dataPath);
                logger.info("[Config] Created data directory: {}", dataPath);
            } else {
                logger.info("[Config] Data directory: {}", dataPath);
            }
            // dumpfiles 디렉토리 생성 (원본 힙덤프 저장)
            Path dumpFilesPath = Paths.get(heapDumpDirectory, "dumpfiles");
            if (!Files.exists(dumpFilesPath)) {
                Files.createDirectories(dumpFilesPath);
                logger.info("[Config] Created dumpfiles directory: {}", dumpFilesPath);
            } else {
                logger.info("[Config] Dumpfiles directory: {}", dumpFilesPath);
            }
        } catch (IOException e) {
            logger.error("[Config] Failed to create heap dump directory: {} — {}", heapDumpDirectory, e.getMessage());
            throw new RuntimeException("Failed to initialize heap dump directory: " + heapDumpDirectory, e);
        }
    }

    private void validateMatCli() {
        logger.info("[Config] MAT CLI path: {}", matCliPath);
        File matFile = new File(matCliPath);

        // 1) 파일 존재 여부
        if (!matFile.exists()) {
            matCliReady = false;
            matCliStatusMessage = "MAT CLI script not found at: " + matCliPath;
            logger.error("┌─────────────────────────────────────────────────┐");
            logger.error("│  MAT CLI STATUS: NOT FOUND                      │");
            logger.error("├─────────────────────────────────────────────────┤");
            logger.error("│  Path: {}", matCliPath);
            logger.error("│                                                 │");
            logger.error("│  해결 방법:                                      │");
            logger.error("│  1. Eclipse MAT를 설치하세요                     │");
            logger.error("│     https://eclipse.dev/mat/downloads.php       │");
            logger.error("│  2. ParseHeapDump.sh 경로를 확인하세요            │");
            logger.error("│  3. application.properties에서 mat.cli.path를    │");
            logger.error("│     올바른 경로로 설정하세요                       │");
            logger.error("│                                                 │");
            logger.error("│  힙 덤프 분석 기능이 동작하지 않습니다.            │");
            logger.error("└─────────────────────────────────────────────────┘");
            return;
        }

        // 2) 일반 파일인지 확인 (디렉토리가 아닌지)
        if (!matFile.isFile()) {
            matCliReady = false;
            matCliStatusMessage = "MAT CLI path is not a regular file: " + matCliPath;
            logger.error("[Config] MAT CLI STATUS: INVALID — path exists but is not a regular file (directory?): {}", matCliPath);
            return;
        }

        // 3) 읽기 권한 확인
        if (!matFile.canRead()) {
            matCliReady = false;
            matCliStatusMessage = "MAT CLI script is not readable: " + matCliPath;
            logger.error("[Config] MAT CLI STATUS: NOT READABLE — 파일 읽기 권한이 없습니다: {}", matCliPath);
            logger.error("[Config] → 해결: chmod +r {}", matCliPath);
            return;
        }

        // 4) 실행 권한 확인 및 자동 부여
        if (!matFile.canExecute()) {
            logger.warn("[Config] MAT CLI is not executable, attempting to set execute permission: {}", matCliPath);
            boolean set = matFile.setExecutable(true);
            if (!set || !matFile.canExecute()) {
                matCliReady = false;
                matCliStatusMessage = "MAT CLI script is not executable and permission could not be set: " + matCliPath;
                logger.error("[Config] MAT CLI STATUS: NOT EXECUTABLE — 실행 권한을 부여할 수 없습니다: {}", matCliPath);
                logger.error("[Config] → 해결: chmod +x {}", matCliPath);
                return;
            }
            logger.info("[Config] MAT CLI execute permission set successfully");
        }

        // 5) 파일 크기 확인 (비어있는 파일이 아닌지)
        if (matFile.length() == 0) {
            matCliReady = false;
            matCliStatusMessage = "MAT CLI script is empty (0 bytes): " + matCliPath;
            logger.error("[Config] MAT CLI STATUS: EMPTY FILE — 파일 크기가 0입니다: {}", matCliPath);
            return;
        }

        // 모든 검증 통과
        matCliReady = true;
        matCliStatusMessage = "Ready";
        logger.info("┌─────────────────────────────────────────────────┐");
        logger.info("│  MAT CLI STATUS: READY                          │");
        logger.info("├─────────────────────────────────────────────────┤");
        logger.info("│  Path: {}", matCliPath);
        logger.info("│  Size: {} bytes", matFile.length());
        logger.info("│  Executable: true                               │");
        logger.info("│  Readable: true                                 │");
        logger.info("└─────────────────────────────────────────────────┘");
    }

    private void validateThreadPoolConfig() {
        if (threadPoolCoreSize < 3) {
            logger.warn("[Config] analysis.thread-pool.core-size={} — 3 미만이면 대기열 알림이 지연될 수 있습니다 (권장: 3 이상)", threadPoolCoreSize);
        }
        if (threadPoolMaxSize < threadPoolCoreSize) {
            logger.warn("[Config] analysis.thread-pool.max-size({})가 core-size({})보다 작아 core-size로 보정합니다", threadPoolMaxSize, threadPoolCoreSize);
            threadPoolMaxSize = threadPoolCoreSize;
        }
        if (threadPoolQueueCapacity < 1) {
            logger.warn("[Config] analysis.thread-pool.queue-capacity={} — 최소 1 이상이어야 합니다. 기본값 12로 보정합니다", threadPoolQueueCapacity);
            threadPoolQueueCapacity = 12;
        }
        logger.info("[Config] 분석 스레드 풀: core={}, max={}, queue={}", threadPoolCoreSize, threadPoolMaxSize, threadPoolQueueCapacity);
    }

    public String  getHeapDumpDirectory()        { return heapDumpDirectory; }
    public String  getDataDirectory()            { return heapDumpDirectory + File.separator + "data"; }
    public String  getDumpFilesDirectory()       { return heapDumpDirectory + File.separator + "dumpfiles"; }
    public String  getMatCliPath()               { return matCliPath; }
    public boolean isKeepUnreachableObjects()    { return keepUnreachableObjects; }
    public boolean isMatCliReady()               { return matCliReady; }
    public String  getMatCliStatusMessage()      { return matCliStatusMessage; }
    public int     getMatTimeoutMinutes()        { return matTimeoutMinutes; }
    public int     getSseEmitterTimeoutMinutes() { return sseEmitterTimeoutMinutes; }
    public int     getDashboardHistoryMaxDisplay(){ return dashboardHistoryMaxDisplay; }
    public void    setDashboardHistoryMaxDisplay(int v) { this.dashboardHistoryMaxDisplay = v; }
    public int     getDiskWarningUsagePercent()  { return diskWarningUsagePercent; }
    public long    getDiskWarningFreeSpaceMb()   { return diskWarningFreeSpaceMb; }
    public int     getTopObjectsMaxDisplay()     { return topObjectsMaxDisplay; }
    public int     getMatLogMaxDisplayChars()    { return matLogMaxDisplayChars; }
    public int     getProgressLogUpdateLines()   { return progressLogUpdateLines; }
    public int     getThreadPoolCoreSize()      { return threadPoolCoreSize; }
    public int     getThreadPoolMaxSize()        { return threadPoolMaxSize; }
    public int     getThreadPoolQueueCapacity()  { return threadPoolQueueCapacity; }
    public boolean isCompressAfterAnalysis()    { return compressAfterAnalysis; }

    // ── 코어 덤프 getters ─────────────────────────────────────────
    public String  getCoreDumpDirectory()        { return coreDumpDirectory; }
    public String  getGdbCliPath()               { return gdbCliPath; }
    public boolean isGdbCliReady()               { return gdbCliReady; }
    public String  getGdbCliStatusMessage()      { return gdbCliStatusMessage; }
    public int     getCoreDumpTimeoutMinutes()   { return coreDumpTimeoutMinutes; }

    /** 소스 보기 허용 루트 — 절대경로만, 빈 칸·상대경로는 버린다. 비면 소스 보기가 모두 거부된다. */
    public java.util.List<String> getCoreDumpSourceAllowedRoots() {
        return parseSourceRoots(coreDumpSourceAllowedRoots);
    }

    public static java.util.List<String> parseSourceRoots(String raw) {
        if (raw == null || raw.isBlank()) return java.util.List.of();
        return java.util.Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> s.startsWith("/"))
                .toList();
    }

    // ── sosreport getters ────────────────────────────────────────
    public String  getSosReportDirectory()              { return sosReportDirectory; }
    public String  getSosReportDumpFilesDirectory()     { return sosReportDirectory + File.separator + "dumpfiles"; }
    public String  getSosReportTmpDirectory()           { return sosReportDirectory + File.separator + "tmp"; }
    public long    getSosReportMaxFileBytes()           { return sosReportMaxFileBytes; }
    public long    getSosReportExtractMaxBytes()        { return sosReportExtractMaxBytes; }
    public int     getSosReportExtractMaxEntries()      { return sosReportExtractMaxEntries; }
    public long    getSosReportExtractMaxFileBytes()    { return sosReportExtractMaxFileBytes; }
    public long    getSosReportExtractMinFreeBytes()    { return sosReportExtractMinFreeBytes; }
    public int     getSosReportXzMemoryKb()             { return sosReportXzMemoryKb; }
    public int     getSosReportAnalysisTimeoutMinutes() { return sosReportAnalysisTimeoutMinutes; }
    public boolean isSosReportXsosEnabled()             { return sosReportXsosEnabled; }
    public String  getSosReportXsosPath()               { return sosReportXsosPath; }
    public String  getSosReportXsosBwrapPath()          { return sosReportXsosBwrapPath; }
    public String  getSosReportXsosArgs()               { return sosReportXsosArgs; }
    public int     getSosReportXsosTimeoutSeconds()     { return sosReportXsosTimeoutSeconds; }
    public int     getSosReportViewChunkBytes()         { return sosReportViewChunkBytes; }
    public int     getSosReportSearchMaxHits()          { return sosReportSearchMaxHits; }
    public int     getSosReportSearchTimeoutSeconds()   { return sosReportSearchTimeoutSeconds; }

    // ── 스레드 덤프 getters ───────────────────────────────────────
    public String  getThreadDumpDirectory()              { return threadDumpDirectory; }
    public String  getThreadDumpDumpFilesDirectory()     { return threadDumpDirectory + File.separator + "dumpfiles"; }
    public String  getThreadDumpTmpDirectory()           { return threadDumpDirectory + File.separator + "tmp"; }
    public long    getThreadDumpMaxFileBytes()           { return threadDumpMaxFileBytes; }
    public int     getThreadDumpMaxLineChars()           { return threadDumpMaxLineChars; }
    public int     getThreadDumpMaxThreadsPerSnapshot()  { return threadDumpMaxThreadsPerSnapshot; }
    public int     getThreadDumpMaxSnapshots()           { return threadDumpMaxSnapshots; }
    public int     getThreadDumpAnalysisTimeoutMinutes() { return threadDumpAnalysisTimeoutMinutes; }
    public int     getThreadDumpMatchToleranceMin()      { return threadDumpMatchToleranceMin; }

    // ── GC 로그 getters ───────────────────────────────────────────
    public String  getGcLogDirectory()             { return gcLogDirectory; }
    public String  getGcLogDumpFilesDirectory()    { return gcLogDirectory + File.separator + "dumpfiles"; }
    public String  getGcLogTmpDirectory()          { return gcLogDirectory + File.separator + "tmp"; }
    public long    getGcLogMaxFileBytes()          { return gcLogMaxFileBytes; }
    public int     getGcLogMaxLineChars()          { return gcLogMaxLineChars; }
    public int     getGcLogAnalysisTimeoutMinutes(){ return gcLogAnalysisTimeoutMinutes; }
    public int     getGcLogMatchToleranceMin()     { return gcLogMatchToleranceMin; }
    public boolean isGcLogGroupEnabled()           { return gcLogGroupEnabled; }
    public long    getGcLogGroupMaxOverlapSeconds(){ return gcLogGroupMaxOverlapSeconds; }
    public long    getGcLogGroupMaxGapMinutes()    { return gcLogGroupMaxGapMinutes; }
    public long    getGcLogGroupGzTailMaxBytes()   { return gcLogGroupGzTailMaxBytes; }

    // ── LLM getters ────────────────────────────────────────────
    public boolean isLlmEnabled()              { return llmEnabled; }
    public String  getLlmProvider()             { return llmProvider; }
    public String  getLlmApiUrl()               { return llmApiUrl; }
    public String  getLlmModel()                { return llmModel; }
    public String  getLlmApiKey()               { return llmApiKey; }
    public int     getLlmMaxInputTokens()       { return llmMaxInputTokens; }
    public int     getLlmMaxOutputTokens()      { return llmMaxOutputTokens; }
    public int     getLlmTimeoutConnectSeconds(){ return llmTimeoutConnectSeconds; }
    public int     getLlmTimeoutReadSeconds()   { return llmTimeoutReadSeconds; }
    public boolean isLlmSslVerify()             { return llmSslVerify; }
    public boolean isLlmRateLimitEnabled()      { return llmRateLimitEnabled; }
    public int     getLlmRateLimitPerSecond()   { return llmRateLimitPerSecond; }
    public int     getLlmRateLimitPerMinute()   { return llmRateLimitPerMinute; }
    public int     getLlmRateLimitPerDay()      { return llmRateLimitPerDay; }
    public int     getLlmRateLimitConcurrent()  { return llmRateLimitConcurrent; }
    public boolean isLlmGuardInputCheckEnabled()        { return llmGuardInputCheckEnabled; }
    public boolean isLlmGuardOutputMaskEnabled()        { return llmGuardOutputMaskEnabled; }
    public boolean isLlmGuardOutputInstructionEnabled() { return llmGuardOutputInstructionEnabled; }
    public boolean isPromptSecurityEnabled()            { return promptSecurityEnabled; }
    public String  getPromptSecurityMode()              { return promptSecurityMode; }
    public String  getPromptSecurityProtectUrl()        { return promptSecurityProtectUrl; }
    public String  getPromptSecurityFileUrl()           { return promptSecurityFileUrl; }
    public String  getPromptSecurityAppId()             { return promptSecurityAppId; }
    public boolean isPromptSecurityCheckPrompt()        { return promptSecurityCheckPrompt; }
    public boolean isPromptSecurityCheckResponse()      { return promptSecurityCheckResponse; }
    public boolean isPromptSecurityCheckFile()          { return promptSecurityCheckFile; }
    public boolean isPromptSecurityFailOpen()           { return promptSecurityFailOpen; }
    public int     getPromptSecurityConnectTimeoutSeconds() { return promptSecurityConnectTimeoutSeconds; }
    public int     getPromptSecurityReadTimeoutSeconds()    { return promptSecurityReadTimeoutSeconds; }
    public int     getPromptSecurityFileMaxWaitSeconds()    { return promptSecurityFileMaxWaitSeconds; }
    public String  getPromptSecurityFilePolicyName()    { return promptSecurityFilePolicyName; }
    public boolean isPromptSecuritySslVerify()          { return promptSecuritySslVerify; }

    // ── RAG getters ────────────────────────────────────────────
    public boolean isRagEnabled()           { return ragEnabled; }
    public String  getRagElasticsearchUrl() { return ragElasticsearchUrl; }
    public String  getRagAuthType()         { return ragAuthType; }
    public String  getRagUsername()         { return ragUsername; }
    public String  getRagPassword()         { return ragPassword; }
    public String  getRagApiKey()           { return ragApiKey; }
    public String  getRagIndex()            { return ragIndex; }
    public boolean isRagSslVerify()         { return ragSslVerify; }
    public String  getRagSearchMode()       { return ragSearchMode; }
    public String  getRagTextField()        { return ragTextField; }
    public int     getRagTopK()             { return ragTopK; }
    public double  getRagMinScore()         { return ragMinScore; }
    public int     getRagTimeoutSeconds()   { return ragTimeoutSeconds; }
    // Phase 2 — semantic-server
    public String  getRagSemanticQueryType()    { return ragSemanticQueryType; }
    public String  getRagSemanticModelId()      { return ragSemanticModelId; }
    public String  getRagSemanticTokensField()  { return ragSemanticTokensField; }
    public String  getRagSemanticField()        { return ragSemanticField; }
    // Phase 2 — semantic-client
    public String  getRagEmbeddingProvider()    { return ragEmbeddingProvider; }
    public String  getRagEmbeddingApiUrl()      { return ragEmbeddingApiUrl; }
    public String  getRagEmbeddingApiKey()      { return ragEmbeddingApiKey; }
    public String  getRagEmbeddingModel()       { return ragEmbeddingModel; }
    public int     getRagEmbeddingDimension()   { return ragEmbeddingDimension; }
    public int     getRagEmbeddingTimeoutSeconds() { return ragEmbeddingTimeoutSeconds; }
    public String  getRagKnnVectorField()       { return ragKnnVectorField; }
    public int     getRagKnnNumCandidates()     { return ragKnnNumCandidates; }

    // Phase 3 — Chroma
    public String  getRagChromaUrl()            { return ragChromaUrl; }
    public String  getRagChromaApiPath()        { return ragChromaApiPath; }
    public String  getRagChromaTenant()         { return ragChromaTenant; }
    public String  getRagChromaDatabase()       { return ragChromaDatabase; }
    public String  getRagChromaCollection()     { return ragChromaCollection; }
    public String  getRagChromaAuthType()       { return ragChromaAuthType; }
    public String  getRagChromaToken()          { return ragChromaToken; }
    public String  getRagChromaSpace()          { return ragChromaSpace; }
    public int     getRagChromaTimeoutSeconds() { return ragChromaTimeoutSeconds; }
    public boolean isRagChromaSslVerify()       { return ragChromaSslVerify; }

    public boolean isRagChunkingEnabled()        { return ragChunkingEnabled; }
    public String  getRagChunkingStrategy()       { return ragChunkingStrategy; }
    public int     getRagChunkingSize()           { return ragChunkingSize; }
    public int     getRagChunkingOverlap()        { return ragChunkingOverlap; }
    public int     getRagChunkingMaxChunksPerDoc(){ return ragChunkingMaxChunksPerDoc; }
    public int     getRagChunkingMaxTotalChars()  { return ragChunkingMaxTotalChars; }

    // ── 로그인 2차인증 getters ─────────────────────────────────
    public String  getTwoFactorMode()        { return twoFactorMode; }
    public String  getTwoFactorAdminPolicy() { return twoFactorAdminPolicy; }
    public String  getSsoEndpointUrl()  { return ssoEndpointUrl; }
    public String  getSsoClientId()     { return ssoClientId; }
    public String  getSsoClientSecret() { return ssoClientSecret; }
    public String  getSsoRedirectUri()  { return ssoRedirectUri; }
    public int     getPasswordExpiryDays()        { return passwordExpiryDays; }
    public boolean isPasswordExpiryAdminExempt()  { return passwordExpiryAdminExempt; }
    public boolean isAccountLockoutEnabled()      { return accountLockoutEnabled; }
    public int     getAccountLockoutThreshold()   { return accountLockoutThreshold; }
    public boolean isAccountLockoutAdminExempt()  { return accountLockoutAdminExempt; }
    public boolean isProxyIpEnabled()             { return proxyIpEnabled; }
    public String  getProxyIpAddresses()          { return proxyIpAddresses; }
    public boolean isConcurrentLoginLimit()       { return concurrentLoginLimit; }
}
