package com.heapdump.analyzer.service.promptsecurity;

import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.model.entity.LlmGuardLog;
import com.heapdump.analyzer.service.LlmConfigService;
import com.heapdump.analyzer.service.llmguard.LlmGuardLogService;
import com.heapdump.analyzer.service.llmguard.LlmGuardService;
import com.heapdump.analyzer.util.LlmGuardContext;
import com.heapdump.analyzer.util.SecretMask;
import com.heapdump.analyzer.util.SecretValue;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 사내 Prompt Security(PS) 연동 — 설정·판정·기록 진입점 (2026-12-21, 정보보호본부 가이드 v1.7).
 *
 * <p><b>무엇을 보나</b> — LLM 에 보내기 전 프롬프트({@code /api/protect} {@code prompt}), 사용자에게 돌려주기 전 응답
 * ({@code response}), 사용자가 올린 첨부 파일({@code /api/sanitizeFile} 업로드 → jobId → 결과 폴링).
 * 호출 지점은 {@code LlmConfigService} 의 게이트(모든 LLM 호출)와, 저장보다 앞에서 검사해야 하는 채팅 컨트롤러다
 * ({@link #screenChatInput} — 같은 요청의 게이트는 {@link LlmGuardContext#markPromptScreened} 표지로 다시 보지 않는다).
 *
 * <p><b>어떻게 적용하나</b> — 앱 쪽 {@link PsMode}(관리자 전환). PROTECT 는 PS 의 action 을 따른다(동기 호출).
 * DETECT 는 비동기로 검사·기록만 하고 원문을 그대로 통과시킨다. 호출 오류는 PROTECT 에서만 장애 정책
 * ({@code failOpen}, 기본 허용)을 따른다.
 *
 * <p><b>자체 LLM Guard 대체</b> — {@link #isActive()} 가 참이면 {@code LlmGuardService} 의 입력 점검·출력 가림이 건너뛴다
 * (사용자 결정 2026-12-21). APP-ID 가 없거나 URL 이 비면 활성이 아니므로 자체 점검이 계속 돈다.
 *
 * <p>⚠ APP-ID·검사 본문·{@code violating_findings} 는 로그·이력에 남기지 않는다. 이력에는 정책 이름과 추적 ID 만.
 * <p>⚠ 런타임 설정 14개는 함정 40 의 5곳(HeapDumpConfig @Value · init · 3-hook)에 모두 있어야 한다.
 */
@Service
public class PromptSecurityService {

    private static final Logger logger = LoggerFactory.getLogger(PromptSecurityService.class);

    public static final String DEFAULT_PROTECT_URL = "http://apnortheast.prompt.security:8000/api/protect";
    public static final String DEFAULT_FILE_URL = "http://apnortheast.prompt.security:8000/api/sanitizeFile";
    /** 가이드 4.2 "파일 처리 시간 제한: 3분". */
    public static final int FILE_MAX_WAIT_CAP_SECONDS = 180;

    /** 차단(PS block, 또는 PROTECT·fail-closed 에서 검사 실패) 응답 코드 — 비-레이트리밋 코드라 HTTP 200 유지. */
    public static final String CODE_BLOCKED = "PROMPT_SECURITY_BLOCKED";
    public static final String CODE_ERROR = "PROMPT_SECURITY_ERROR";
    public static final String CODE_APP_ID_REENTRY = "PS_APP_ID_REENTRY_REQUIRED";
    /** 내용을 풀 수 없는 첨부 — 검사하지 못하므로 보내지 않는다(S8-009). 채팅 첨부 검사와 같은 코드다. */
    static final String CODE_FILE_INVALID = "FILE_INVALID";

    static final String MSG_FILE_INVALID = "첨부 내용을 읽을 수 없어 보안 검사(Prompt Security)를 하지 못했습니다. 파일을 다시 첨부하세요.";
    static final String MSG_APP_ID_REENTRY = "Prompt Security 서버 주소가 바뀌었습니다. 저장된 APP-ID 는 새 서버로 보내지 않습니다 — APP-ID 를 다시 입력하세요.";

    static final String MSG_PROMPT_BLOCKED = "입력 내용이 보안 정책(Prompt Security)에 따라 차단되었습니다. "
            + "개인정보·중요정보나 허용되지 않는 요청이 들어 있는지 확인해 주세요.";
    static final String MSG_RESPONSE_BLOCKED = "AI 응답이 보안 정책(Prompt Security)에 따라 차단되었습니다.";
    static final String MSG_FILE_BLOCKED = "첨부 파일이 보안 정책(Prompt Security)에 따라 차단되었습니다";
    static final String MSG_ERROR = "보안 검사(Prompt Security)를 완료하지 못해 요청을 처리하지 않았습니다. "
            + "잠시 후 다시 시도하거나 관리자에게 문의하세요.";
    static final String MSG_RESTORE_FAILED = "AI 응답의 일부가 보안 정책(Prompt Security)에 따라 가려졌지만 "
            + "결과 형식을 복원하지 못해 표시하지 않았습니다.";

    private static final long FILE_CACHE_TTL_MS = 10 * 60 * 1000L;
    private static final int FILE_CACHE_MAX = 256;

    private final HeapDumpConfig config;
    private final LlmGuardLogService logService;
    private final ObjectMapper mapper = new ObjectMapper();

    // ── 런타임 설정 (함정 40 — 5곳 동기화) ─────────────────────────
    private volatile boolean enabled = false;
    /** properties 전용(2026-12-29) — {@link #init()} 만 정한다. settings.json·관리자 API 로 바꾸지 않는다(함정 150). */
    private volatile PsMode mode = PsMode.DETECT;
    private volatile String protectUrl = DEFAULT_PROTECT_URL;
    private volatile String fileUrl = DEFAULT_FILE_URL;
    /** settings.json / application.properties 에는 ENC(...) 로 저장. */
    private final SecretValue appId = SecretValue.empty();
    private volatile boolean checkPrompt = true;
    private volatile boolean checkResponse = true;
    private volatile boolean checkFile = true;
    private volatile boolean failOpen = true;
    private volatile int connectTimeoutSeconds = 3;
    private volatile int readTimeoutSeconds = 10;
    private volatile int fileMaxWaitSeconds = FILE_MAX_WAIT_CAP_SECONDS;
    private volatile String filePolicyName = "";
    private volatile boolean sslVerify = true;

    /** 저장된 APP-ID 가 아직 평문이면 true — 기동 시 1회 재봉인 트리거(설정 값이 아니라 상태). */
    private volatile boolean appIdUnsealed;

    /** 파일 결과 폴링 간격 — 테스트가 줄인다(설정 아님). */
    long filePollIntervalMs = 2000L;

    /** DETECT 비동기 검사 — 스레드 2, 대기열 200, 넘치면 버리고 WARN(요청 흐름을 막지 않는다). */
    private final ThreadPoolExecutor detectExecutor;
    /** 통과한 첨부 sha256 → 통과 시각. 같은 파일을 다시 보낼 때 재업로드하지 않는다. */
    private final Map<String, Long> filePassCache = Collections.synchronizedMap(
            new LinkedHashMap<String, Long>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Long> e) { return size() > FILE_CACHE_MAX; }
            });

    public PromptSecurityService(HeapDumpConfig config, LlmGuardLogService logService) {
        this.config = config;
        this.logService = logService;
        AtomicInteger seq = new AtomicInteger();
        this.detectExecutor = new ThreadPoolExecutor(2, 2, 60, TimeUnit.SECONDS, new LinkedBlockingQueue<>(200), r -> {
            Thread t = new Thread(r, "ps-detect-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        this.detectExecutor.allowCoreThreadTimeOut(true);
    }

    @PostConstruct
    public void init() {
        if (config == null) return;
        this.enabled = config.isPromptSecurityEnabled();
        this.mode = PsMode.parse(config.getPromptSecurityMode());
        if (!PsMode.isKnown(config.getPromptSecurityMode())) {
            logger.warn("[PromptSecurity] prompt-security.mode 값을 알 수 없어 DETECT 로 동작합니다 — PROTECT 또는 DETECT 로 적으세요");
        }
        this.protectUrl = orDefault(config.getPromptSecurityProtectUrl(), DEFAULT_PROTECT_URL);
        this.fileUrl = orDefault(config.getPromptSecurityFileUrl(), DEFAULT_FILE_URL);
        adopt(config.getPromptSecurityAppId());
        this.checkPrompt = config.isPromptSecurityCheckPrompt();
        this.checkResponse = config.isPromptSecurityCheckResponse();
        this.checkFile = config.isPromptSecurityCheckFile();
        this.failOpen = config.isPromptSecurityFailOpen();
        this.connectTimeoutSeconds = clamp(config.getPromptSecurityConnectTimeoutSeconds(), 1, 30, 3);
        this.readTimeoutSeconds = clamp(config.getPromptSecurityReadTimeoutSeconds(), 1, 120, 10);
        this.fileMaxWaitSeconds = clamp(config.getPromptSecurityFileMaxWaitSeconds(), 10, FILE_MAX_WAIT_CAP_SECONDS,
                FILE_MAX_WAIT_CAP_SECONDS);
        this.filePolicyName = nz(config.getPromptSecurityFilePolicyName());
        this.sslVerify = config.isPromptSecuritySslVerify();
    }

    /**
     * 기동 완료 시 상태 한 줄 — settings.json 복원까지 끝난 값이다. 사내망 반영 직후 PS 가 실제로 동작하는지 로그로 본다.
     * APP-ID 는 있는지만 쓴다.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void logStateOnReady() {
        logger.info("[PromptSecurity] action=state enabled={} active={} mode={} appIdSet={} checks=prompt:{},response:{},file:{} failOpen={} protectUrl={}",
                enabled, isActive(), mode, isAppIdSet(), checkPrompt, checkResponse, checkFile, failOpen, protectUrl);
    }

    @PreDestroy
    public void shutdown() {
        detectExecutor.shutdownNow();
    }

    private void adopt(String stored) {
        SecretValue loaded = SecretValue.load(stored);
        this.appId.adoptFrom(loaded);
        this.appIdUnsealed = stored != null && !stored.trim().isEmpty() && !"null".equals(stored)
                && !(stored.startsWith("ENC(") && stored.endsWith(")"));
        if (!loaded.isHealthy()) {
            logger.warn("[PromptSecurity] 저장된 APP-ID 를 사용할 수 없습니다 — {} (/settings/llm#ps 에서 재입력 필요)", loaded.issue());
        } else if (this.appIdUnsealed) {
            logger.warn("[PromptSecurity] APP-ID 가 평문으로 저장돼 있습니다 — 다음 설정 저장 시 ENC(...) 로 자동 봉인됩니다");
        }
    }

    // ── 상태·설정 조회 ─────────────────────────────────────────────

    /** 연동이 실제로 동작하는가 — 켜져 있고 APP-ID·검사 URL 이 있다. 자체 LLM Guard 대체 판정도 이것이다. */
    public boolean isActive() {
        return enabled && isAppIdUsable() && protectUrl != null && !protectUrl.trim().isEmpty();
    }

    public boolean isEnabled()        { return enabled; }
    public PsMode getMode()           { return mode; }
    public boolean isProtect()        { return mode == PsMode.PROTECT; }
    public String getProtectUrl()     { return protectUrl; }
    public String getFileUrl()        { return fileUrl; }
    public boolean isCheckPrompt()    { return checkPrompt; }
    public boolean isCheckResponse()  { return checkResponse; }
    public boolean isCheckFile()      { return checkFile; }
    public boolean isFailOpen()       { return failOpen; }
    public int getConnectTimeoutSeconds() { return connectTimeoutSeconds; }
    public int getReadTimeoutSeconds()    { return readTimeoutSeconds; }
    public int getFileMaxWaitSeconds()    { return fileMaxWaitSeconds; }
    public String getFilePolicyName()     { return filePolicyName; }
    public boolean isSslVerify()          { return sslVerify; }

    public boolean isAppIdSet()       { return appId.isSet(); }
    public boolean isAppIdHealthy()   { return appId.isHealthy(); }
    public String getAppIdIssue()     { return appId.issue() != null ? appId.issue() : ""; }
    public boolean isAppIdUnsealed()  { return appIdUnsealed && appId.isSet(); }
    private boolean isAppIdUsable()   { String v = appId.usable(); return v != null && !v.trim().isEmpty(); }

    /** 관리자 화면 표시용 — 앞은 보이지 않고 꼬리 4자만(SecretMask). 손상이면 '손상됨'. ADMIN 응답에만 싣는다. */
    public String getAppIdMasked() {
        if (!appId.isSet()) return "";
        if (!appId.isHealthy()) return SecretMask.CORRUPTED;
        return SecretMask.key(appId.raw());
    }

    /** 관리자 화면·facade 가 주고받는 설정 묶음. {@code appId}: null = 유지, "" = 삭제, 그 외 = 새 값. */
    public static final class Settings {
        public boolean enabled;
        public String protectUrl;
        public String fileUrl;
        public String appId;
        public boolean checkPrompt = true;
        public boolean checkResponse = true;
        public boolean checkFile = true;
        public boolean failOpen = true;
        public int connectTimeoutSeconds = 3;
        public int readTimeoutSeconds = 10;
        public int fileMaxWaitSeconds = FILE_MAX_WAIT_CAP_SECONDS;
        public String filePolicyName = "";
        public boolean sslVerify = true;
    }

    public Settings currentSettings() {
        Settings s = new Settings();
        s.enabled = enabled;
        s.protectUrl = protectUrl;
        s.fileUrl = fileUrl;
        s.appId = null;
        s.checkPrompt = checkPrompt;
        s.checkResponse = checkResponse;
        s.checkFile = checkFile;
        s.failOpen = failOpen;
        s.connectTimeoutSeconds = connectTimeoutSeconds;
        s.readTimeoutSeconds = readTimeoutSeconds;
        s.fileMaxWaitSeconds = fileMaxWaitSeconds;
        s.filePolicyName = filePolicyName;
        s.sslVerify = sslVerify;
        return s;
    }

    /** 입력 검증 — 문제 문구, 없으면 null. 관리자 API 가 저장 전에 부른다. */
    public static String validate(Settings s) {
        if (s == null) return "설정이 비어 있습니다.";
        String e = validateUrl("검사(Protect) API URL", s.protectUrl);
        if (e != null) return e;
        e = validateUrl("파일 검사 API URL", s.fileUrl);
        if (e != null) return e;
        if (s.connectTimeoutSeconds < 1 || s.connectTimeoutSeconds > 30) return "연결 시간 초과는 1~30초여야 합니다.";
        if (s.readTimeoutSeconds < 1 || s.readTimeoutSeconds > 120) return "응답 시간 초과는 1~120초여야 합니다.";
        if (s.fileMaxWaitSeconds < 10 || s.fileMaxWaitSeconds > FILE_MAX_WAIT_CAP_SECONDS) {
            return "파일 검사 최대 대기는 10~" + FILE_MAX_WAIT_CAP_SECONDS + "초여야 합니다(가이드: 파일 처리 시간 제한 3분).";
        }
        if (s.filePolicyName != null && (s.filePolicyName.length() > 100 || hasControl(s.filePolicyName))) {
            return "파일 정책 이름은 100자 이하, 줄바꿈 없이 입력하세요.";
        }
        if (s.appId != null && !s.appId.isEmpty()
                && (s.appId.length() > 256 || hasControl(s.appId) || s.appId.trim().contains(" "))) {
            return "APP-ID 형식이 올바르지 않습니다(공백·줄바꿈 없이 256자 이하).";
        }
        return null;
    }

    private static String validateUrl(String label, String url) {
        if (url == null || url.trim().isEmpty()) return label + " 를 입력하세요.";
        if (url.length() > 500 || hasControl(url)) return label + " 형식이 올바르지 않습니다.";
        try {
            URI u = URI.create(url.trim());
            String sc = u.getScheme();
            if (sc == null || !(sc.equalsIgnoreCase("http") || sc.equalsIgnoreCase("https")) || u.getHost() == null) {
                return label + " 는 http:// 또는 https:// 로 시작하는 주소여야 합니다.";
            }
        } catch (IllegalArgumentException e) {
            return label + " 형식이 올바르지 않습니다.";
        }
        return null;
    }

    /** PS 주소의 서버를 바꾸면서 새 APP-ID 를 함께 주지 않았을 때(보안 조치 S8-010). */
    public static class AppIdReentryRequiredException extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        AppIdReentryRequiredException() {
            super(MSG_APP_ID_REENTRY);
        }
    }

    /**
     * 저장된 APP-ID 는 저장된 두 주소(검사·파일 검사)의 서버로만 보낸다 — 아니면 주소만 바꿔 화면에서 가려 둔 값을
     * 다른 서버로 빼낼 수 있다. LLM API Key 의 규칙(S5-015)과 같은 판정이다.
     */
    private boolean isKnownServer(String url) {
        return LlmConfigService.sameServer(protectUrl, url) || LlmConfigService.sameServer(fileUrl, url);
    }

    /**
     * 설정 적용(검증 후). 저장된 APP-ID 가 있는데 서버가 바뀌면 새 APP-ID 가 있어야 한다.
     * 새 APP-ID 를 주소보다 먼저 쓴다 — {@link #callProtect}·{@link #callFile} 은 주소를 먼저 읽으므로 '새 주소 + 옛 APP-ID' 조합이 생기지 않는다.
     * 영속화는 facade({@code HeapDumpAnalyzerService.setPromptSecuritySettings})가 한다.
     *
     * @throws AppIdReentryRequiredException 새 APP-ID 가 필요한데 없을 때 — 아무것도 바꾸지 않는다
     */
    public synchronized void apply(Settings s) {
        String err = validate(s);
        if (err != null) throw new IllegalArgumentException(err);
        if (s.appId == null && appId.isSet() && !(isKnownServer(s.protectUrl) && isKnownServer(s.fileUrl))) {
            throw new AppIdReentryRequiredException();
        }
        if (s.appId != null) {
            this.appId.set(s.appId.trim());
            this.appIdUnsealed = false;   // 새 값은 저장 시 ENC 로 봉인된다
        }
        this.enabled = s.enabled;
        this.protectUrl = s.protectUrl.trim();
        this.fileUrl = s.fileUrl.trim();
        this.checkPrompt = s.checkPrompt;
        this.checkResponse = s.checkResponse;
        this.checkFile = s.checkFile;
        this.failOpen = s.failOpen;
        this.connectTimeoutSeconds = s.connectTimeoutSeconds;
        this.readTimeoutSeconds = s.readTimeoutSeconds;
        this.fileMaxWaitSeconds = s.fileMaxWaitSeconds;
        this.filePolicyName = nz(s.filePolicyName).trim();
        this.sslVerify = s.sslVerify;
        filePassCache.clear();   // 정책·대상이 바뀌었을 수 있다
    }

    // ── 영속화 hook (함정 40) ─────────────────────────────────────

    public void applyFromSettings(Map<String, Object> saved) {
        if (saved.containsKey("promptSecurityEnabled")) this.enabled = bool(saved.get("promptSecurityEnabled"));
        // 모드는 properties 전용 — 예전 저장본에 남은 값은 쓰지 않고, 다르면 알린다(다음 저장 때 사라진다)
        if (saved.containsKey("promptSecurityMode")
                && PsMode.parse(String.valueOf(saved.get("promptSecurityMode"))) != mode) {
            logger.warn("[PromptSecurity] settings.json 의 이전 모드 {} 는 쓰지 않습니다 — application.properties 의 prompt-security.mode={} 로 동작합니다",
                    PsMode.parse(String.valueOf(saved.get("promptSecurityMode"))), mode);
        }
        if (saved.containsKey("promptSecurityProtectUrl")) {
            this.protectUrl = orDefault(String.valueOf(saved.get("promptSecurityProtectUrl")), DEFAULT_PROTECT_URL);
        }
        if (saved.containsKey("promptSecurityFileUrl")) {
            this.fileUrl = orDefault(String.valueOf(saved.get("promptSecurityFileUrl")), DEFAULT_FILE_URL);
        }
        if (saved.containsKey("promptSecurityAppId")) adopt(String.valueOf(saved.get("promptSecurityAppId")));
        if (saved.containsKey("promptSecurityCheckPrompt")) this.checkPrompt = bool(saved.get("promptSecurityCheckPrompt"));
        if (saved.containsKey("promptSecurityCheckResponse")) this.checkResponse = bool(saved.get("promptSecurityCheckResponse"));
        if (saved.containsKey("promptSecurityCheckFile")) this.checkFile = bool(saved.get("promptSecurityCheckFile"));
        if (saved.containsKey("promptSecurityFailOpen")) this.failOpen = bool(saved.get("promptSecurityFailOpen"));
        if (saved.containsKey("promptSecurityConnectTimeoutSeconds")) {
            this.connectTimeoutSeconds = clamp(intOf(saved.get("promptSecurityConnectTimeoutSeconds"), 3), 1, 30, 3);
        }
        if (saved.containsKey("promptSecurityReadTimeoutSeconds")) {
            this.readTimeoutSeconds = clamp(intOf(saved.get("promptSecurityReadTimeoutSeconds"), 10), 1, 120, 10);
        }
        if (saved.containsKey("promptSecurityFileMaxWaitSeconds")) {
            this.fileMaxWaitSeconds = clamp(intOf(saved.get("promptSecurityFileMaxWaitSeconds"), FILE_MAX_WAIT_CAP_SECONDS),
                    10, FILE_MAX_WAIT_CAP_SECONDS, FILE_MAX_WAIT_CAP_SECONDS);
        }
        if (saved.containsKey("promptSecurityFilePolicyName")) {
            Object v = saved.get("promptSecurityFilePolicyName");
            this.filePolicyName = v == null ? "" : String.valueOf(v);
        }
        if (saved.containsKey("promptSecuritySslVerify")) this.sslVerify = bool(saved.get("promptSecuritySslVerify"));
    }

    public void collectSettings(Map<String, Object> settings) {
        settings.put("promptSecurityEnabled", enabled);
        settings.put("promptSecurityProtectUrl", protectUrl);
        settings.put("promptSecurityFileUrl", fileUrl);
        if (putSecret(settings, "promptSecurityAppId", appId)) {
            appIdUnsealed = false;   // 봉인된 값이 기록됐다
        }
        settings.put("promptSecurityCheckPrompt", checkPrompt);
        settings.put("promptSecurityCheckResponse", checkResponse);
        settings.put("promptSecurityCheckFile", checkFile);
        settings.put("promptSecurityFailOpen", failOpen);
        settings.put("promptSecurityConnectTimeoutSeconds", connectTimeoutSeconds);
        settings.put("promptSecurityReadTimeoutSeconds", readTimeoutSeconds);
        settings.put("promptSecurityFileMaxWaitSeconds", fileMaxWaitSeconds);
        settings.put("promptSecurityFilePolicyName", filePolicyName);
        settings.put("promptSecuritySslVerify", sslVerify);
    }

    public void collectApplicationProperties(Map<String, String> updates) {
        updates.put("prompt-security.enabled", String.valueOf(enabled));
        // prompt-security.mode 는 쓰지 않는다 — 사람이 파일에서 바꾼 값을 재기동 전에 옛 값으로 덮는다(함정 150)
        updates.put("prompt-security.protect-url", nz(protectUrl));
        updates.put("prompt-security.file-url", nz(fileUrl));
        putSecret(updates, "prompt-security.app-id", appId);
        updates.put("prompt-security.check.prompt", String.valueOf(checkPrompt));
        updates.put("prompt-security.check.response", String.valueOf(checkResponse));
        updates.put("prompt-security.check.file", String.valueOf(checkFile));
        updates.put("prompt-security.fail-open", String.valueOf(failOpen));
        updates.put("prompt-security.timeout.connect-seconds", String.valueOf(connectTimeoutSeconds));
        updates.put("prompt-security.timeout.read-seconds", String.valueOf(readTimeoutSeconds));
        updates.put("prompt-security.file.max-wait-seconds", String.valueOf(fileMaxWaitSeconds));
        updates.put("prompt-security.file.policy-name", nz(filePolicyName));
        updates.put("prompt-security.ssl.verify", String.valueOf(sslVerify));
    }

    /** 시크릿 기록 — 암호화 실패면 키를 생략해 기존 저장값을 지킨다(LlmConfigService.putSecret 과 같은 규약). */
    private static <T> boolean putSecret(Map<String, T> target, String key, SecretValue secret) {
        String stored = secret.forStorage();
        if (stored == null) {
            logger.error("[Settings] '{}' AES 암호화 실패 — 키를 기록하지 않고 기존 저장값을 유지합니다", key);
            return false;
        }
        @SuppressWarnings("unchecked")
        T value = (T) stored;
        target.put(key, value);
        return true;
    }

    // ── 판정 결과 ─────────────────────────────────────────────────

    /** 검사 1건을 앱이 어떻게 적용할지. 검사를 건너뛰었거나(비활성·토글 OFF·DETECT 비동기) 통과면 {@link #pass}. */
    public static final class Decision {
        public final PsVerdict.Outcome outcome;
        /** 통과면 그대로 쓸 텍스트(가린 경우 가린 텍스트). 거부면 null. */
        public final String text;
        public final String code;
        public final String message;
        /** 동기 검사 결과(건너뛰었거나 비동기면 null). */
        public final PsVerdict verdict;
        /** {@link #screenResponseJson} 의 modify 결과를 다시 파싱한 값. */
        public final Object parsed;

        Decision(PsVerdict.Outcome outcome, String text, String code, String message, PsVerdict verdict, Object parsed) {
            this.outcome = outcome;
            this.text = text;
            this.code = code;
            this.message = message;
            this.verdict = verdict;
            this.parsed = parsed;
        }

        static Decision pass(String text) { return new Decision(PsVerdict.Outcome.PASS, text, null, null, null, null); }

        public boolean denied()   { return outcome == PsVerdict.Outcome.DENY; }
        public boolean modified() { return outcome == PsVerdict.Outcome.PASS_MODIFIED; }
    }

    /** 채팅 입력 검사 결과. 통과면 {@code messages} 가 LLM·저장에 쓸 목록(가린 경우 사본). */
    public static final class ChatScreen {
        public final boolean allowed;
        public final List<Map<String, String>> messages;
        /** 마지막 user 메시지를 가렸으면 가린 문구(화면이 지역 이력을 바꾼다), 아니면 null. */
        public final String modifiedPrompt;
        public final String code;
        public final String message;

        ChatScreen(boolean allowed, List<Map<String, String>> messages, String modifiedPrompt, String code, String message) {
            this.allowed = allowed;
            this.messages = messages;
            this.modifiedPrompt = modifiedPrompt;
            this.code = code;
            this.message = message;
        }

        static ChatScreen pass(List<Map<String, String>> messages) { return new ChatScreen(true, messages, null, null, null); }
        static ChatScreen deny(Decision d) { return new ChatScreen(false, null, null, d.code, d.message); }

        /** done 이벤트·JSON 결과에 실을 신호(가리지 않았으면 null). */
        public Map<String, Object> signal() {
            if (modifiedPrompt == null) return null;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("promptModified", true);
            m.put("prompt", modifiedPrompt);
            return m;
        }
    }

    // ── 판정 API ─────────────────────────────────────────────────

    /** 프롬프트 사전 검사(동기 PROTECT / 비동기 DETECT). */
    public Decision screenPrompt(String user, String text) {
        return screenText(PsVerdict.Target.PROMPT, user, text, checkPrompt);
    }

    /** 응답 사후 검사(동기 PROTECT / 비동기 DETECT). */
    public Decision screenResponse(String user, String text) {
        return screenText(PsVerdict.Target.RESPONSE, user, text, checkResponse);
    }

    /**
     * 이미 사용자에게 흘려보낸 스트림 응답의 사후 검사 — 모드와 무관하게 비동기 기록만 한다(적용하지 않는다).
     * DETECT 스트림 또는 응답 검사가 버퍼 없이 진행된 경우에 쓴다.
     */
    public void detectResponse(String user, String text) {
        if (!isActive() || !checkResponse || text == null || text.trim().isEmpty()) return;
        final LlmGuardContext.Snapshot ctx = LlmGuardContext.capture();
        final String who = user == null || user.isEmpty() ? "system" : user;
        submitDetect(PsVerdict.Target.RESPONSE, () -> {
            PsVerdict v = callProtect(PsVerdict.Target.RESPONSE, who, text);
            record(who, ctx, PsVerdict.Target.RESPONSE, v, PsMode.DETECT, v.outcome(PsMode.DETECT, true));
        });
    }

    /**
     * 게이트용 프롬프트 검사 — 같은 요청에서 컨트롤러가 이미 검사한 문구면 건너뛴다.
     * @param alreadyScreened 호출자가 {@link LlmGuardContext#isPromptScreened} 로 미리 본 값(첨부를 본문에 접기 전 원문 기준)
     */
    public Decision gatePrompt(String user, String text, boolean alreadyScreened) {
        if (alreadyScreened) return Decision.pass(text);
        return screenPrompt(user, text);
    }

    /**
     * 분석 결과(JSON 맵) 응답 검사 — 직렬화해 한 번에 본다. modify 면 가린 JSON 을 다시 파싱해 {@link Decision#parsed} 에 둔다.
     * 다시 파싱하지 못하면 표시하지 않는다(fail-closed — 가리기 전 값을 내보내는 것보다 낫다).
     */
    public Decision screenResponseJson(String user, Object data) {
        if (!isActive() || !checkResponse || data == null) return Decision.pass(null);
        String json;
        try {
            json = mapper.writeValueAsString(data);
        } catch (JacksonException e) {
            logger.warn("[PromptSecurity] 응답 직렬화 실패 — 검사 오류로 처리: {}", e.toString());
            PsVerdict v = PsVerdict.error("PS_BAD_RESPONSE", 0, "응답 직렬화 실패");
            PsVerdict.Outcome o = v.outcome(mode, failOpen);
            return o == PsVerdict.Outcome.DENY ? new Decision(o, null, CODE_ERROR, MSG_ERROR, v, null) : Decision.pass(null);
        }
        Decision d = screenText(PsVerdict.Target.RESPONSE, LlmGuardContext.capture(), user, json, true);
        if (!d.modified()) return d;
        try {
            Object parsed = mapper.readValue(d.text, Object.class);
            return new Decision(d.outcome, d.text, null, null, d.verdict, parsed);
        } catch (JacksonException e) {
            logger.warn("[PromptSecurity] action=response-restore-failed id={} — 가린 JSON 을 파싱하지 못해 표시하지 않음",
                    d.verdict != null ? d.verdict.promptResponseId : null);
            return new Decision(PsVerdict.Outcome.DENY, null, CODE_BLOCKED, MSG_RESTORE_FAILED, d.verdict, null);
        }
    }

    private Decision screenText(PsVerdict.Target target, String user, String text, boolean toggle) {
        if (!toggle) return Decision.pass(text);
        return screenText(target, LlmGuardContext.capture(), user, text, true);
    }

    private Decision screenText(PsVerdict.Target target, LlmGuardContext.Snapshot ctx, String user, String text, boolean toggle) {
        if (!toggle || !isActive() || text == null || text.trim().isEmpty()) return Decision.pass(text);
        final PsMode m = mode;
        final boolean fo = failOpen;
        final String who = user == null || user.isEmpty() ? "system" : user;
        if (m == PsMode.DETECT) {
            submitDetect(target, () -> {
                PsVerdict v = callProtect(target, who, text);
                record(who, ctx, target, v, m, v.outcome(m, fo));
            });
            return Decision.pass(text);
        }
        PsVerdict v = callProtect(target, who, text);
        PsVerdict.Outcome o = v.outcome(m, fo);
        record(who, ctx, target, v, m, o);
        return toDecision(target, v, o, text, null);
    }

    /**
     * 첨부 파일 검사 — 업로드 → jobId → 결과 폴링(가이드 4절). 통과(log)한 파일은 sha256 로 10분 기억해 다시 올리지 않는다.
     * DETECT 는 비동기라 언제나 통과.
     */
    public Decision screenFile(String user, String name, String mediaType, byte[] data) {
        if (!isActive() || !checkFile || data == null || data.length == 0) return Decision.pass(null);
        final String hash = sha256Hex(data);
        if (recentlyPassed(hash)) return Decision.pass(null);
        final PsMode m = mode;
        final boolean fo = failOpen;
        final String who = user == null || user.isEmpty() ? "system" : user;
        final LlmGuardContext.Snapshot ctx = LlmGuardContext.capture();
        if (m == PsMode.DETECT) {
            submitDetect(PsVerdict.Target.FILE, () -> {
                PsVerdict v = callFile(name, mediaType, data);
                if (v.kind == PsVerdict.Kind.LOG) filePassCache.put(hash, System.currentTimeMillis());
                record(who, ctx, PsVerdict.Target.FILE, v, m, v.outcome(m, fo));
            });
            return Decision.pass(null);
        }
        PsVerdict v = callFile(name, mediaType, data);
        PsVerdict.Outcome o = v.outcome(m, fo);
        if (v.kind == PsVerdict.Kind.LOG) filePassCache.put(hash, System.currentTimeMillis());
        record(who, ctx, PsVerdict.Target.FILE, v, m, o);
        return toDecision(PsVerdict.Target.FILE, v, o, null, name);
    }

    /**
     * 채팅 입력 검사 — <b>저장·RAG·게이트보다 앞</b>에서 부른다(함정 85 와 같은 이유: 차단·가림 전 원문이 저장되면
     * 다음 턴 이력으로 LLM 에 간다). 첨부 파일 → 마지막 user 메시지 순. 통과하면 같은 요청의 게이트가 다시 보지 않도록
     * {@link LlmGuardContext#markPromptScreened} 표지를 남긴다.
     */
    public ChatScreen screenChatInput(String user, List<Map<String, String>> messages, List<Map<String, Object>> attachments) {
        if (!isActive() || messages == null || messages.isEmpty()) return ChatScreen.pass(messages);
        if (attachments != null && checkFile) {
            for (Map<String, Object> att : attachments) {
                if (att == null) continue;
                byte[] bytes;
                try {
                    if (!(att.get("data") instanceof String data)) throw new IllegalArgumentException("data 가 문자열이 아님");
                    bytes = Base64.getDecoder().decode(data);
                } catch (IllegalArgumentException e) {
                    // 건너뛰면 검사 없이 나간다 — 이미지는 받은 문자열을 그대로 LLM 에 넘긴다(S8-009). 모드와 관계없이 거부한다
                    logger.warn("[PromptSecurity] action=file-rejected reason=undecodable by={}", user);
                    return new ChatScreen(false, null, null, CODE_FILE_INVALID, MSG_FILE_INVALID);
                }
                String name = att.get("name") != null ? String.valueOf(att.get("name")) : "file";
                String mt = att.get("mediaType") != null ? String.valueOf(att.get("mediaType")) : null;
                Decision d = screenFile(user, name, mt, bytes);
                if (d.denied()) return ChatScreen.deny(d);
            }
        }
        int idx = LlmGuardService.lastUserIndex(messages);
        if (idx < 0 || messages.get(idx) == null) return ChatScreen.pass(messages);
        String content = messages.get(idx).get("content");
        Decision d = screenPrompt(user, content);
        if (d.denied()) return ChatScreen.deny(d);
        List<Map<String, String>> out = messages;
        String modified = null;
        if (d.modified()) {
            out = new ArrayList<>(messages);
            Map<String, String> m = new LinkedHashMap<>(messages.get(idx));
            m.put("content", d.text);
            out.set(idx, m);
            modified = d.text;
        }
        LlmGuardContext.markPromptScreened(out.get(idx).get("content"));
        return new ChatScreen(true, out, modified, null, null);
    }

    private Decision toDecision(PsVerdict.Target target, PsVerdict v, PsVerdict.Outcome o, String original, String fileName) {
        switch (o) {
            case PASS_MODIFIED:
                return new Decision(o, v.modifiedText, null, null, v, null);
            case DENY: {
                if (v.isError()) return new Decision(o, null, CODE_ERROR, MSG_ERROR, v, null);
                String msg = target == PsVerdict.Target.RESPONSE ? MSG_RESPONSE_BLOCKED
                        : target == PsVerdict.Target.FILE
                            ? MSG_FILE_BLOCKED + (fileName != null ? " (" + PsResponseParser.clip(fileName) + ")." : ".")
                            : MSG_PROMPT_BLOCKED;
                return new Decision(o, null, CODE_BLOCKED, msg, v, null);
            }
            default:
                return new Decision(o, original, null, null, v, null);
        }
    }

    private boolean recentlyPassed(String hash) {
        Long at = filePassCache.get(hash);
        if (at == null) return false;
        if (System.currentTimeMillis() - at > FILE_CACHE_TTL_MS) {
            filePassCache.remove(hash);
            return false;
        }
        return true;
    }

    private void submitDetect(PsVerdict.Target target, Runnable task) {
        try {
            detectExecutor.execute(() -> {
                try {
                    task.run();
                } catch (RuntimeException e) {
                    logger.warn("[PromptSecurity] DETECT 검사 실패 target={} — 흐름에는 영향 없음: {}", target.field, e.toString());
                }
            });
        } catch (RejectedExecutionException e) {
            logger.warn("[PromptSecurity] action=detect-dropped target={} — 비동기 검사 대기열이 가득 차 이번 검사를 건너뜀", target.field);
        }
    }

    // ── PS 호출 ──────────────────────────────────────────────────

    private PromptSecurityClient.Conn conn() {
        return new PromptSecurityClient.Conn(appId.usable(), connectTimeoutSeconds * 1000, readTimeoutSeconds * 1000, sslVerify);
    }

    PsVerdict callProtect(PsVerdict.Target target, String user, String text) {
        String url = protectUrl;   // 주소를 APP-ID 보다 먼저 읽는다(apply 참고)
        return callProtect(url, conn(), target, user, text);
    }

    private PsVerdict callProtect(String url, PromptSecurityClient.Conn c, PsVerdict.Target target, String user, String text) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put(target == PsVerdict.Target.RESPONSE ? "response" : "prompt", text);
        body.put("user", user);
        String json;
        try {
            json = mapper.writeValueAsString(body);
        } catch (JacksonException e) {
            return PsVerdict.error("PS_IO", 0, "요청 직렬화 실패");
        }
        PromptSecurityClient.Result r = PromptSecurityClient.postJson(url, json, c);
        if (r.failure != null) return r.failure;
        return PsResponseParser.parseProtect(r.status, r.body, target);
    }

    PsVerdict callFile(String name, String mediaType, byte[] data) {
        String url = fileUrl;   // 주소를 APP-ID 보다 먼저 읽는다(apply 참고)
        PromptSecurityClient.Conn c = conn();
        PromptSecurityClient.Result up = PromptSecurityClient.postFile(url, name, mediaType, data, filePolicyName, c);
        if (up.failure != null) return up.failure;
        PsResponseParser.JobStart js = PsResponseParser.parseJobStart(up.status, up.body);
        if (js.error != null) return js.error;
        long deadline = System.currentTimeMillis() + fileMaxWaitSeconds * 1000L;
        while (true) {
            PromptSecurityClient.Result g = PromptSecurityClient.getFileResult(url, js.jobId, c);
            if (g.failure != null) return g.failure;
            PsResponseParser.FilePoll p = PsResponseParser.parseFilePoll(g.status, g.body);
            if (p.done) return p.verdict;
            long remain = deadline - System.currentTimeMillis();
            if (remain <= 0) {
                return PsVerdict.error("PS_FILE_TIMEOUT", 0, "파일 검사 시간 초과(" + fileMaxWaitSeconds + "초)");
            }
            try {
                Thread.sleep(Math.min(filePollIntervalMs, remain));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return PsVerdict.error("PS_IO", 0, "파일 검사 대기 중 중단됨");
            }
        }
    }

    // ── 관리자: 연결 시험 ──────────────────────────────────────────

    /**
     * 저장 전 폼 값으로 {@code /api/protect} 를 1회 부른다. {@code form.appId} 가 비면 저장된 APP-ID 를 쓰되, 저장된 주소와 같은 서버일 때만이다(S8-010).
     * 기록하지 않는다(시험 문구는 관리자가 넣은 값).
     */
    public Map<String, Object> testConnection(Settings form, String text, String user) {
        Map<String, Object> m = new LinkedHashMap<>();
        String err = validate(form);
        if (err != null) {
            m.put("success", false);
            m.put("errorCode", "INVALID_SETTINGS");
            m.put("error", err);
            return m;
        }
        boolean typed = form.appId != null && !form.appId.trim().isEmpty();
        if (!typed && appId.isSet() && !isKnownServer(form.protectUrl)) {
            m.put("success", false);
            m.put("errorCode", CODE_APP_ID_REENTRY);
            m.put("error", MSG_APP_ID_REENTRY);
            logger.warn("[PromptSecurity] action=test result=REJECTED reason=app-id-reentry-required by={}", user);
            return m;
        }
        String id = typed ? form.appId.trim() : appId.usable();
        if (id == null || id.trim().isEmpty()) {
            m.put("success", false);
            m.put("errorCode", "NO_APP_ID");
            m.put("error", "APP-ID 가 없습니다. APP-ID 를 입력하거나 먼저 저장하세요.");
            return m;
        }
        String t = text == null || text.trim().isEmpty() ? "Prompt Security connection test" : text;
        if (t.length() > 20_000) t = t.substring(0, 20_000);
        PromptSecurityClient.Conn c = new PromptSecurityClient.Conn(id, form.connectTimeoutSeconds * 1000,
                form.readTimeoutSeconds * 1000, form.sslVerify);
        long t0 = System.currentTimeMillis();
        PsVerdict v = callProtect(form.protectUrl.trim(), c, PsVerdict.Target.PROMPT, user == null ? "system" : user, t);
        long elapsed = System.currentTimeMillis() - t0;
        m.put("success", !v.isError());
        m.put("action", v.isError() ? null : v.resultLabel());
        m.put("monitorOnly", v.monitorOnly);
        m.put("violations", v.violations);
        m.put("promptResponseId", v.promptResponseId);
        m.put("psLatencyMs", v.latencyMs >= 0 ? v.latencyMs : null);
        m.put("elapsedMs", elapsed);
        m.put("httpStatus", v.httpStatus);
        if (v.kind == PsVerdict.Kind.MODIFY) m.put("modifiedText", v.modifiedText);
        if (v.isError()) {
            m.put("errorCode", v.errorCode);
            m.put("error", v.reason);
        }
        if (!v.isError() && isProtect() && v.monitorOnly) {
            m.put("warning", "PS 정책이 Detect(monitor_only=true)로 처리했습니다 — 앱이 Protect 여도 차단·가림이 일어나지 않습니다.");
        }
        logger.info("[PromptSecurity] action=test result={} status={} errorCode={} monitorOnly={} id={} elapsedMs={} by={}",
                v.resultLabel(), v.httpStatus, v.errorCode, v.monitorOnly, v.promptResponseId, elapsed, user);
        return m;
    }

    // ── 기록 ─────────────────────────────────────────────────────

    /** 앱 로그는 항상, 탐지 이력은 {@link PsVerdict#logAction} 이 null 이 아닐 때만. 실패해도 던지지 않는다. */
    void record(String user, LlmGuardContext.Snapshot ctx, PsVerdict.Target target, PsVerdict v, PsMode m,
                PsVerdict.Outcome outcome) {
        try {
            String feature = ctx != null ? ctx.feature() : "system";
            if (v.isError()) {
                logger.warn("[PromptSecurity] action={}-check result=error mode={} outcome={} errorCode={} status={} reason={} user={} feature={}",
                        target.field, m, outcome, v.errorCode, v.httpStatus, v.reason, user, feature);
            } else {
                logger.info("[PromptSecurity] action={}-check result={} mode={} outcome={} monitorOnly={} violations={} id={} latencyMs={} user={} feature={}",
                        target.field, v.resultLabel(), m, outcome, v.monitorOnly, v.violations, v.promptResponseId,
                        v.latencyMs, user, feature);
            }
            String act = v.logAction(m);
            if (act == null || logService == null) return;
            LlmGuardLog l = new LlmGuardLog();
            l.setEventId(UUID.randomUUID().toString());
            l.setDetectedAt(LocalDateTime.now());
            l.setUsername(cut(user, 50));
            l.setClientIp(ctx != null ? ctx.clientIp() : null);
            l.setDirection(target == PsVerdict.Target.RESPONSE ? LlmGuardLog.DIR_OUTPUT : LlmGuardLog.DIR_INPUT);
            l.setAction(act);
            l.setFeature(cut(feature, 30));
            l.setRequestUri(ctx != null ? ctx.requestUri() : null);
            l.setRuleId(null);
            l.setRuleName(cut("Prompt Security" + (v.violations.isEmpty() ? "" : ": " + String.join(", ", v.violations)), 100));
            l.setCategory(LlmGuardLog.CATEGORY_PS);
            l.setMatchCount(Math.max(1, v.violations.size()));
            l.setSample(cut(sampleOf(target, v, m, outcome), 500));
            logService.write(Collections.singletonList(l));
        } catch (RuntimeException e) {
            logger.warn("[PromptSecurity] 기록 실패 — 흐름은 계속: {}", e.toString());
        }
    }

    /** 이력 '발췌' 칸 — 원문 없이 대상·모드·결과·추적 ID 만. */
    static String sampleOf(PsVerdict.Target target, PsVerdict v, PsMode m, PsVerdict.Outcome outcome) {
        StringBuilder sb = new StringBuilder();
        sb.append("대상=").append(target.label).append(" · 모드=").append(m).append(" · 결과=").append(v.resultLabel());
        if (v.monitorOnly) sb.append(" · monitor_only");
        if (v.isError()) {
            sb.append(" · 오류=").append(v.errorCode);
            if (v.reason != null) sb.append('(').append(v.reason).append(')');
            sb.append(" · 처리=").append(outcome == PsVerdict.Outcome.DENY ? "차단(fail-closed)" : "허용");
        } else if (m == PsMode.DETECT && v.kind != PsVerdict.Kind.LOG) {
            sb.append(" · 조치 미적용(Detect)");
        }
        if (v.promptResponseId != null) sb.append(" · id=").append(v.promptResponseId);
        return sb.toString();
    }

    // ── 유틸 ─────────────────────────────────────────────────────

    static String sha256Hex(byte[] data) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder sb = new StringBuilder(h.length * 2);
            for (byte b : h) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 미지원", e);
        }
    }

    private static String cut(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static boolean hasControl(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isISOControl(s.charAt(i))) return true;
        }
        return false;
    }

    private static String nz(String s) { return s == null ? "" : s; }

    private static String orDefault(String v, String def) {
        return v == null || v.trim().isEmpty() || "null".equals(v) ? def : v.trim();
    }

    private static boolean bool(Object v) {
        return Boolean.parseBoolean(String.valueOf(v));
    }

    private static int intOf(Object v, int def) {
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static int clamp(int v, int min, int max, int def) {
        if (v <= 0) return def;
        return Math.max(min, Math.min(max, v));
    }
}
