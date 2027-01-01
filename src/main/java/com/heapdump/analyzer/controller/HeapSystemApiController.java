package com.heapdump.analyzer.controller;

import com.heapdump.analyzer.util.PublicErrors;
import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.config.SessionTimeoutPolicy;
import com.heapdump.analyzer.model.HeapAnalysisResult;
import com.heapdump.analyzer.model.HeapDumpFile;
import com.heapdump.analyzer.service.AccountLockPolicyConfigService;
import com.heapdump.analyzer.service.HeapDumpAnalyzerService;
import com.heapdump.analyzer.service.LlmConfigService;
import com.heapdump.analyzer.service.LlmModelCatalog;
import com.heapdump.analyzer.service.LlmRateLimitService;
import com.heapdump.analyzer.service.PasswordPolicyConfigService;
import com.heapdump.analyzer.service.TwoFactorConfigService;
import com.heapdump.analyzer.util.AesEncryptor;
import com.heapdump.analyzer.util.AuthUtil;
import com.heapdump.analyzer.util.FilenameValidator;
import com.heapdump.analyzer.util.FormatUtils;
import com.heapdump.analyzer.util.PersistOutcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import javax.sql.DataSource;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 시스템/설정/DB/MAT/디스크 관련 API (Phase 4B-2).
 */
@Controller
public class HeapSystemApiController {

    private static final Logger logger = LoggerFactory.getLogger(HeapSystemApiController.class);

    private static final Pattern DB_URL_PATTERN = Pattern.compile("//([^:/]+)(?::(\\d+))?/([^?]+)");

    private final HeapDumpAnalyzerService analyzerService;
    private final LlmConfigService llmConfig;
    private final LlmRateLimitService llmRateLimitService;
    private final HeapDumpConfig config;
    private final DataSourceProperties dataSourceProperties;
    private final DataSource dataSource;
    private final com.heapdump.analyzer.service.SessionTimeoutEnforcer sessionTimeoutEnforcer;
    private final TwoFactorConfigService twoFactorConfig;
    private final PasswordPolicyConfigService passwordPolicyConfig;
    private final AccountLockPolicyConfigService accountLockPolicyConfig;
    private final com.heapdump.analyzer.service.ClientIpConfigService clientIpConfig;
    private final com.heapdump.analyzer.service.ConcurrentLoginConfigService concurrentLoginConfig;
    private final com.heapdump.analyzer.service.DbHealthService dbHealth;

    /** 접속 중 사용자의 '비밀번호 초기화' 표시 조회(2026-11-27) — 선택 주입. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.heapdump.analyzer.service.UserService userService;

    public HeapSystemApiController(HeapDumpAnalyzerService analyzerService,
                                   LlmConfigService llmConfig,
                                   LlmRateLimitService llmRateLimitService,
                                   HeapDumpConfig config,
                                   DataSourceProperties dataSourceProperties,
                                   DataSource dataSource,
                                   TwoFactorConfigService twoFactorConfig,
                                   PasswordPolicyConfigService passwordPolicyConfig,
                                   AccountLockPolicyConfigService accountLockPolicyConfig,
                                   com.heapdump.analyzer.service.ClientIpConfigService clientIpConfig,
                                   com.heapdump.analyzer.service.ConcurrentLoginConfigService concurrentLoginConfig,
                                   com.heapdump.analyzer.service.DbHealthService dbHealth,
                                   com.heapdump.analyzer.service.SessionTimeoutEnforcer sessionTimeoutEnforcer) {
        this.dbHealth = dbHealth;
        this.sessionTimeoutEnforcer = sessionTimeoutEnforcer;
        this.analyzerService = analyzerService;
        this.llmConfig = llmConfig;
        this.llmRateLimitService = llmRateLimitService;
        this.config = config;
        this.dataSourceProperties = dataSourceProperties;
        this.dataSource = dataSource;
        this.twoFactorConfig = twoFactorConfig;
        this.passwordPolicyConfig = passwordPolicyConfig;
        this.accountLockPolicyConfig = accountLockPolicyConfig;
        this.clientIpConfig = clientIpConfig;
        this.concurrentLoginConfig = concurrentLoginConfig;
    }

    // ── 공통 헬퍼 ─────────────────────────────────────────

    /** boolean 토글 응답 — {key: enabled, message}. 응답 키는 엔드포인트별 고유(프런트 참조 유지). */
    private static ResponseEntity<Map<String, Object>> toggleResponse(String key, boolean enabled, String message,
                                                                      boolean persisted) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put(key, enabled);
        resp.put("message", message);
        PersistOutcome.put(resp, persisted);
        return ResponseEntity.ok(resp);
    }

    /**
     * 숫자 설정 적용 — IllegalArgumentException 시 {success:false,message}+400, 성공 시 onSuccess 가 응답 키 채움.
     * {@code apply} 는 settings.json 기록 성공 여부를 돌려준다(S6-003).
     */
    private static ResponseEntity<Map<String, Object>> applyValidatedSetting(
            java.util.function.BooleanSupplier apply, java.util.function.Consumer<Map<String, Object>> onSuccess) {
        Map<String, Object> resp = new LinkedHashMap<>();
        final boolean persisted;
        try {
            persisted = apply.getAsBoolean();
        } catch (IllegalArgumentException e) {
            resp.put("success", false);
            resp.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(resp);
        }
        resp.put("success", true);
        onSuccess.accept(resp);
        PersistOutcome.put(resp, persisted);
        return ResponseEntity.ok(resp);
    }

    @PostMapping("/api/settings/unreachable")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> setUnreachable(@RequestParam boolean enabled,
                                                              java.security.Principal principal) {
        boolean persisted = analyzerService.setKeepUnreachableObjects(enabled);
        logger.info("[Settings] action=unreachable value={} by={}", enabled, AuthUtil.who(principal));
        return toggleResponse("keepUnreachableObjects", enabled, "Setting updated. Takes effect on next analysis.", persisted);
    }

    @PostMapping("/api/settings/compress")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> setCompressAfterAnalysis(@RequestParam boolean enabled,
                                                                        java.security.Principal principal) {
        boolean persisted = analyzerService.setCompressAfterAnalysis(enabled);
        logger.info("[Settings] action=compress value={} by={}", enabled, AuthUtil.who(principal));
        return toggleResponse("compressAfterAnalysis", enabled, "Setting updated. Takes effect on next analysis.", persisted);
    }

    @PostMapping("/api/settings/allow-all-extensions")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> setAllowAllExtensions(@RequestParam boolean enabled,
                                                                     java.security.Principal principal) {
        boolean persisted = analyzerService.setAllowAllExtensions(enabled);
        logger.info("[Settings] action=allow-all-extensions value={} by={}", enabled, AuthUtil.who(principal));
        return toggleResponse("allowAllExtensions", enabled, "확장자 제한 해제 = " + enabled + ". 다음 업로드부터 즉시 반영됩니다.", persisted);
    }

    @PostMapping("/api/settings/max-upload-size")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> setMaxUploadSize(@RequestParam long bytes,
                                                                java.security.Principal principal) {
        long gb = bytes / (1024L * 1024 * 1024);
        return applyValidatedSetting(() -> analyzerService.setMaxUploadSizeBytes(bytes), resp -> {
            resp.put("maxUploadSizeBytes", bytes);
            resp.put("maxUploadSizeFormatted", FormatUtils.formatBytes(bytes));
            resp.put("requireRestart", true);
            resp.put("message", "최대 업로드 크기가 " + gb + " GB 로 변경되었습니다. Tomcat 멀티파트 한도는 앱 재시작 후 적용됩니다.");
            logger.info("[Settings] action=max-upload-size value={} gb={} by={}", bytes, gb, AuthUtil.who(principal));
        });
    }

    /**
     * 로그인 2차인증 모드 변경 (off | otp | sso).
     * /api/settings/** 이므로 ADMIN + CSRF 보호 자동 적용.
     */
    @PostMapping("/api/settings/two-factor")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> setTwoFactorMode(@RequestParam String mode,
                                                                org.springframework.security.core.Authentication auth) {
        Map<String, Object> resp = new LinkedHashMap<>();
        if (mode == null || !mode.matches("off|otp|sso")) {
            resp.put("success", false);
            resp.put("message", "mode 는 off | otp | sso 중 하나여야 합니다.");
            return ResponseEntity.badRequest().body(resp);
        }
        // SSO 는 연동 설정(Endpoint URL·Client ID·Client Secret) 이 저장돼 있어야만 활성화 가능
        if ("sso".equals(mode) && !twoFactorConfig.isSsoConfigured()) {
            resp.put("success", false);
            resp.put("message", "SSO 연동 설정(Endpoint URL·Client ID·Client Secret)을 먼저 저장해야 활성화할 수 있습니다.");
            return ResponseEntity.badRequest().body(resp);
        }
        String before = twoFactorConfig.getTwoFactorMode();
        boolean persisted = analyzerService.setTwoFactorMode(mode);
        logger.info("[TwoFactor] action=update field=mode before={} after={} by={}",
                before, mode, auth != null ? auth.getName() : "unknown");
        resp.put("success", true);
        PersistOutcome.put(resp, persisted);
        resp.put("twoFactorMode", mode);
        resp.put("message", "2차인증 모드가 변경되었습니다. 다음 로그인부터 적용됩니다.");
        return ResponseEntity.ok(resp);
    }

    /** 관리자 OTP 정책 변경 (enforce | enforce_no_lock | exempt) */
    @PostMapping("/api/settings/two-factor/admin-policy")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> setTwoFactorAdminPolicy(@RequestParam String policy,
                                                                       org.springframework.security.core.Authentication auth) {
        Map<String, Object> resp = new LinkedHashMap<>();
        if (policy == null || !policy.matches("enforce|enforce_no_lock|exempt")) {
            resp.put("success", false);
            resp.put("message", "policy 는 enforce | enforce_no_lock | exempt 중 하나여야 합니다.");
            return ResponseEntity.badRequest().body(resp);
        }
        String before = twoFactorConfig.getTwoFactorAdminPolicy();
        boolean persisted = analyzerService.setTwoFactorAdminPolicy(policy);
        logger.info("[TwoFactor] action=update field=admin-policy before={} after={} by={}",
                before, policy, auth != null ? auth.getName() : "unknown");
        resp.put("success", true);
        PersistOutcome.put(resp, persisted);
        resp.put("adminPolicy", twoFactorConfig.getTwoFactorAdminPolicy());
        resp.put("message", "관리자 OTP 정책이 변경되었습니다.");
        return ResponseEntity.ok(resp);
    }

    /**
     * SSO 연동 설정 변경. clientSecret: 키 없음/null = 기존 값 유지, 빈 문자열 = 삭제.
     */
    @PostMapping("/api/settings/two-factor/sso")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> setSsoConfig(@RequestBody Map<String, String> body,
                                                            org.springframework.security.core.Authentication auth) {
        boolean persisted = analyzerService.setSsoConfig(
                body.get("endpointUrl"),
                body.get("clientId"),
                body.containsKey("clientSecret") ? body.get("clientSecret") : null,
                body.get("redirectUri"));
        logger.info("[TwoFactor] action=update field=sso-config endpointUrl={} clientId={} redirectUri={} secretSet={} by={}",
                twoFactorConfig.getSsoEndpointUrl(), twoFactorConfig.getSsoClientId(),
                twoFactorConfig.getSsoRedirectUri(), twoFactorConfig.isSsoClientSecretSet(),
                auth != null ? auth.getName() : "unknown");
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        PersistOutcome.put(resp, persisted);
        resp.put("ssoEndpointUrl", twoFactorConfig.getSsoEndpointUrl());
        resp.put("ssoClientId", twoFactorConfig.getSsoClientId());
        resp.put("ssoRedirectUri", twoFactorConfig.getSsoRedirectUri());
        resp.put("ssoClientSecretSet", twoFactorConfig.isSsoClientSecretSet());
        resp.put("message", "SSO 연동 설정이 저장되었습니다.");
        return ResponseEntity.ok(resp);
    }

    /**
     * 비밀번호 만료 정책 변경 (만료 기간(일) + 관리자 예외).
     * /api/settings/** 이므로 ADMIN + CSRF 보호 자동 적용.
     * expiryDays 0 이하 = 만료 미적용(비활성).
     */
    @PostMapping("/api/settings/password-policy")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> setPasswordPolicy(
            @RequestParam int expiryDays,
            @RequestParam boolean adminExempt,
            org.springframework.security.core.Authentication auth) {
        Map<String, Object> resp = new LinkedHashMap<>();
        if (expiryDays < 0 || expiryDays > PasswordPolicyConfigService.MAX_EXPIRY_DAYS) {
            resp.put("success", false);
            resp.put("message", "만료 기간은 0(비활성)~" + PasswordPolicyConfigService.MAX_EXPIRY_DAYS + "일 사이여야 합니다.");
            return ResponseEntity.badRequest().body(resp);
        }
        int before = passwordPolicyConfig.getPasswordExpiryDays();
        boolean beforeExempt = passwordPolicyConfig.isAdminExempt();
        boolean persisted = analyzerService.setPasswordPolicy(expiryDays, adminExempt);
        logger.info("[PwdPolicy] action=update field=expiry before={}d/{} after={}d/{} by={}",
                before, beforeExempt, passwordPolicyConfig.getPasswordExpiryDays(),
                passwordPolicyConfig.isAdminExempt(), auth != null ? auth.getName() : "unknown");
        resp.put("success", true);
        PersistOutcome.put(resp, persisted);
        resp.put("expiryDays", passwordPolicyConfig.getPasswordExpiryDays());
        resp.put("adminExempt", passwordPolicyConfig.isAdminExempt());
        resp.put("enabled", passwordPolicyConfig.isEnabled());
        resp.put("message", passwordPolicyConfig.isEnabled()
                ? "비밀번호 만료 정책이 " + passwordPolicyConfig.getPasswordExpiryDays() + "일로 설정되었습니다. 다음 로그인부터 적용됩니다."
                : "비밀번호 만료 정책이 비활성화되었습니다.");
        return ResponseEntity.ok(resp);
    }

    /**
     * 비밀번호 반복 실패 계정 잠금 정책 변경 (사용 여부 + 임계 횟수 + 관리자 예외).
     * /api/settings/** 이므로 ADMIN + CSRF 보호 자동 적용.
     *
     * 임계 횟수는 정책을 끌 때도 함께 저장한다 — 껐다 켜도 관리자가 정한 값이 남아 있도록.
     */
    @PostMapping("/api/settings/account-lockout")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> setAccountLockPolicy(
            @RequestParam boolean enabled,
            @RequestParam int threshold,
            @RequestParam boolean adminExempt,
            org.springframework.security.core.Authentication auth) {
        Map<String, Object> resp = new LinkedHashMap<>();
        if (threshold < AccountLockPolicyConfigService.MIN_THRESHOLD
                || threshold > AccountLockPolicyConfigService.MAX_THRESHOLD) {
            resp.put("success", false);
            resp.put("message", "잠금 임계 횟수는 " + AccountLockPolicyConfigService.MIN_THRESHOLD
                    + "~" + AccountLockPolicyConfigService.MAX_THRESHOLD + "회 사이여야 합니다.");
            return ResponseEntity.badRequest().body(resp);
        }
        boolean beforeEnabled = accountLockPolicyConfig.isEnabled();
        int beforeThreshold = accountLockPolicyConfig.getThreshold();
        boolean beforeExempt = accountLockPolicyConfig.isAdminExempt();
        boolean persisted = analyzerService.setAccountLockPolicy(enabled, threshold, adminExempt);
        logger.info("[LockPolicy] action=update before={}/{}회/{} after={}/{}회/{} by={}",
                beforeEnabled, beforeThreshold, beforeExempt,
                accountLockPolicyConfig.isEnabled(), accountLockPolicyConfig.getThreshold(),
                accountLockPolicyConfig.isAdminExempt(), auth != null ? auth.getName() : "unknown");
        resp.put("success", true);
        PersistOutcome.put(resp, persisted);
        resp.put("enabled", accountLockPolicyConfig.isEnabled());
        resp.put("threshold", accountLockPolicyConfig.getThreshold());
        resp.put("adminExempt", accountLockPolicyConfig.isAdminExempt());
        resp.put("message", accountLockPolicyConfig.isEnabled()
                ? "비밀번호 " + accountLockPolicyConfig.getThreshold() + "회 연속 실패 시 계정이 잠기도록 설정되었습니다."
                : "비밀번호 반복 실패 잠금이 비활성화되었습니다.");
        return ResponseEntity.ok(resp);
    }

    /**
     * 클라이언트 IP — 프록시 IP 사용 ON/OFF + 프록시 목록 (2026-12-12 v2.7.13, 보안 조치 S1-011 후속).
     * /api/settings/** 이므로 ADMIN + CSRF 보호 자동 적용. 목록은 끌 때도 저장한다 — 껐다 켜도 남아 있도록.
     * 응답의 {@code currentIp} 는 바뀐 설정으로 이 요청을 판정한 값이다(화면의 "기록되는 IP" 갱신용).
     */
    @PostMapping("/api/settings/client-ip")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> setProxyIpPolicy(
            @RequestParam boolean enabled,
            @RequestParam(defaultValue = "") String addresses,
            org.springframework.security.core.Authentication auth,
            jakarta.servlet.http.HttpServletRequest request) {
        Map<String, Object> resp = new LinkedHashMap<>();
        String problem = com.heapdump.analyzer.service.ClientIpConfigService.validate(enabled, addresses);
        if (problem != null) {
            logger.warn("[Security] action=proxy-ip result=REJECTED enabled={} reason={} by={}",
                    enabled, AuthUtil.logSafe(problem), AuthUtil.who(auth));
            resp.put("success", false);
            resp.put("message", problem);
            return ResponseEntity.badRequest().body(resp);
        }
        boolean beforeEnabled = clientIpConfig.isProxyEnabled();
        String beforeAddresses = clientIpConfig.getProxyAddresses();
        boolean persisted = analyzerService.setProxyIpPolicy(enabled, addresses);
        logger.info("[Security] action=proxy-ip enabled={}->{} addresses=[{}]->[{}] by={}",
                beforeEnabled, clientIpConfig.isProxyEnabled(), beforeAddresses, clientIpConfig.getProxyAddresses(),
                AuthUtil.who(auth));
        resp.put("success", true);
        PersistOutcome.put(resp, persisted);
        resp.put("enabled", clientIpConfig.isProxyEnabled());
        resp.put("addresses", clientIpConfig.getProxyAddresses());
        resp.put("currentIp", com.heapdump.analyzer.util.ClientIp.resolve(request));
        resp.put("message", clientIpConfig.isProxyEnabled()
                ? "프록시 IP 사용을 켰습니다 — 등록한 프록시에서 온 요청은 실제 접속 IP 로 기록됩니다."
                : "프록시 IP 사용을 껐습니다 — 직접 연결한 주소를 기록합니다.");
        return ResponseEntity.ok(resp);
    }

    /**
     * 동시 로그인 제한 ON/OFF (2026-12-14, 보안 조치 S2-006 후속). /api/settings/** 이므로 ADMIN + CSRF 보호 자동 적용.
     * 켜도 이미 열려 있는 세션은 끊지 않는다 — 각 계정이 다음에 로그인할 때부터 적용된다.
     */
    @PostMapping("/api/settings/concurrent-login")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> setConcurrentLoginLimit(
            @RequestParam boolean enabled,
            org.springframework.security.core.Authentication auth) {
        boolean before = concurrentLoginConfig.isEnabled();
        boolean persisted = analyzerService.setConcurrentLoginLimit(enabled);
        logger.info("[Session] action=concurrent-login-policy enabled={}->{} by={}",
                before, concurrentLoginConfig.isEnabled(), AuthUtil.who(auth));
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        PersistOutcome.put(resp, persisted);
        resp.put("enabled", concurrentLoginConfig.isEnabled());
        resp.put("message", concurrentLoginConfig.isEnabled()
                ? "동시 로그인 제한을 켰습니다 — 다음 로그인부터 계정당 한 곳에서만 접속됩니다."
                : "동시 로그인 제한을 껐습니다 — 한 계정으로 여러 곳에서 접속할 수 있습니다.");
        return ResponseEntity.ok(resp);
    }

    @PostMapping("/api/settings/database/test")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> testDbConnection(@RequestBody Map<String, String> body,
                                                                java.security.Principal principal) {
        Map<String, Object> resp = new LinkedHashMap<>();
        String host = body.getOrDefault("host", "");
        String port = body.getOrDefault("port", "3306");
        String database = body.getOrDefault("database", "HEAPDB");
        String username = body.getOrDefault("username", "");
        String password = body.getOrDefault("password", "");

        String invalid = validateDbTarget(host, port, database, username);
        if (invalid != null) {
            logger.warn("[Settings] action=database-test result=REJECTED reason={} by={}",
                    AuthUtil.logSafe(invalid), AuthUtil.who(principal));
            resp.put("success", false);
            resp.put("message", invalid);
            return ResponseEntity.badRequest().body(resp);
        }
        String url = "jdbc:mariadb://" + host + ":" + port + "/" + database
                + "?useUnicode=true&characterEncoding=utf8mb4&serverTimezone=Asia/Seoul";
        try {
            Class.forName("org.mariadb.jdbc.Driver");
            try (java.sql.Connection conn = java.sql.DriverManager.getConnection(url, username, password)) {
                if (conn.isValid(5)) {
                    java.sql.DatabaseMetaData meta = conn.getMetaData();
                    resp.put("success", true);
                    resp.put("version", meta.getDatabaseProductName() + " " + meta.getDatabaseProductVersion());
                    resp.put("message", "연결 성공");
                } else {
                    resp.put("success", false);
                    resp.put("message", "연결 실패: 유효하지 않은 연결");
                }
            }
        } catch (Exception e) {
            resp.put("success", false);
            resp.put("message", PublicErrors.forViewer(logger, "연결 실패", e));
        }
        // 폼에 입력한 임의 주소로 나가는 요청이라 대상을 남긴다(계정·비밀번호는 남기지 않는다)
        logger.info("[Settings] action=database-test host={} port={} db={} success={} by={}",
                AuthUtil.logSafe(host), AuthUtil.logSafe(port), AuthUtil.logSafe(database),
                resp.get("success"), AuthUtil.who(principal));
        return ResponseEntity.ok(resp);
    }

    private static final java.util.regex.Pattern DB_HOST = java.util.regex.Pattern.compile(
            "^(?:[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?|\\[[0-9A-Fa-f:.]{2,45}\\])$");
    private static final java.util.regex.Pattern DB_NAME = java.util.regex.Pattern.compile("^[A-Za-z0-9_$]{1,64}$");

    /**
     * DB 연결 대상 형식 검사 — 문제가 없으면 {@code null}, 있으면 화면에 보여 줄 사유(보안 조치 S1-009 후속, 2026-12-13).
     * host·port·database 는 JDBC URL 에 그대로 이어 붙는다. 검사가 없으면 {@code host=x:3306/db?allowLoadLocalInfile=true&…#}
     * 처럼 드라이버 옵션을 끼워 넣거나, 줄바꿈으로 application.properties 에 다른 줄을 만들 수 있었다.
     * 계정 이름은 URL 밖이지만 설정 파일에 쓰이므로 제어 문자와 길이만 본다.
     */
    static String validateDbTarget(String host, String port, String database, String username) {
        if (host == null || !DB_HOST.matcher(host).matches()) {
            return "호스트는 영문·숫자·점·하이픈으로 된 이름이나 IP 만 쓸 수 있습니다.";
        }
        int p;
        try {
            p = (port == null || !port.matches("^\\d{1,5}$")) ? -1 : Integer.parseInt(port);
        } catch (NumberFormatException e) {
            p = -1;
        }
        if (p < 1 || p > 65535) {
            return "포트는 1~65535 사이의 숫자여야 합니다.";
        }
        if (database == null || !DB_NAME.matcher(database).matches()) {
            return "데이터베이스 이름은 영문·숫자·_·$ 로 64자까지 쓸 수 있습니다.";
        }
        if (username != null && (username.length() > 80 || username.chars().anyMatch(Character::isISOControl))) {
            return "계정 이름이 너무 길거나 쓸 수 없는 문자가 들어 있습니다.";
        }
        return null;
    }

    @PostMapping("/api/settings/database")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> saveDatabaseSettings(@RequestBody Map<String, String> body,
                                                                    java.security.Principal principal) {
        Map<String, Object> resp = new LinkedHashMap<>();
        String host = body.getOrDefault("host", "");
        String port = body.getOrDefault("port", "3306");
        String database = body.getOrDefault("database", "HEAPDB");
        String username = body.getOrDefault("username", "");
        String password = body.getOrDefault("password", "");

        if (host.isEmpty() || username.isEmpty() || password.isEmpty()) {
            resp.put("success", false);
            resp.put("message", "호스트, 계정, 패스워드를 모두 입력하세요.");
            return ResponseEntity.badRequest().body(resp);
        }
        String invalid = validateDbTarget(host, port, database, username);
        if (invalid != null) {
            logger.warn("[Settings] action=database result=REJECTED reason={} by={}",
                    AuthUtil.logSafe(invalid), AuthUtil.who(principal));
            resp.put("success", false);
            resp.put("message", invalid);
            return ResponseEntity.badRequest().body(resp);
        }

        String encryptedPw = AesEncryptor.encrypt(password);
        String newUrl = "jdbc:mariadb://" + host + ":" + port + "/" + database
                + "?useUnicode=true&characterEncoding=utf8mb4&serverTimezone=Asia/Seoul";

        File propsFile = analyzerService.findExternalPropertiesFilePublic();
        if (propsFile == null) {
            logger.warn("[Settings] action=database FAILED reason=properties-file-not-found by={}", AuthUtil.who(principal));
            resp.put("success", false);
            resp.put("message", "application.properties 파일을 찾을 수 없습니다.");
            return ResponseEntity.ok(resp);
        }

        try {
            Map<String, String> updates = new LinkedHashMap<>();
            updates.put("spring.datasource.url", newUrl);
            updates.put("spring.datasource.username", username);
            updates.put("spring.datasource.password", "ENC(" + encryptedPw + ")");

            // 값은 properties 형식으로 이스케이프한다(보안 조치 S1-009) — 형식 검사를 통과한 값이라도 한 줄을 벗어나지 않게
            com.heapdump.analyzer.util.PropertiesLines.updateFile(propsFile.toPath(), updates);

            resp.put("success", true);
            resp.put("message", "DB 설정이 저장되었습니다. 변경사항을 적용하려면 앱을 재시작하세요.");
            resp.put("requireRestart", true);
            // 비밀번호는 남기지 않는다
            logger.info("[Settings] action=database host={} port={} db={} user={} by={}",
                    AuthUtil.logSafe(host), AuthUtil.logSafe(port), AuthUtil.logSafe(database),
                    AuthUtil.logSafe(username), AuthUtil.who(principal));
        } catch (Exception e) {
            logger.warn("[Settings] action=database FAILED by={} — {}", AuthUtil.who(principal), AuthUtil.logSafe(e.getMessage()));
            resp.put("success", false);
            resp.put("message", PublicErrors.text(logger, "설정 파일 저장 실패", e));
        }
        return ResponseEntity.ok(resp);
    }

    @GetMapping("/api/mat/heap-check")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> checkHeapBeforeAnalysis(@RequestParam String filename) {
        filename = FilenameValidator.validate(filename);
        Map<String, Object> resp = new LinkedHashMap<>();
        String safe = filename;

        long dumpSize = estimateUncompressedDumpSize(safe);
        long matHeap = analyzerService.getMatHeapSize();
        boolean warning = matHeap > 0 && dumpSize > 0 && dumpSize * 2 > matHeap;

        resp.put("warning", warning);
        resp.put("dumpSize", dumpSize);
        resp.put("dumpSizeFormatted", FormatUtils.formatBytes(dumpSize));
        resp.put("recommendedHeap", FormatUtils.formatBytes(dumpSize * 2));
        resp.put("matHeap", matHeap);
        resp.put("matHeapFormatted", matHeap > 0 ? FormatUtils.formatBytes(matHeap) : "unknown");
        return ResponseEntity.ok(resp);
    }

    /**
     * 힙 경고 판정을 위한 "비압축(압축 해제) 덤프 크기" 추정.
     * 압축된 .gz 만 존재할 때 압축 크기를 그대로 쓰면 실제 크기를 크게 과소평가하므로 비압축 크기를 추정한다.
     * 우선순위: ① 분석 중 tmp 작업본 → ② dumpfiles/ 비압축 원본 → ③ legacy 루트 비압축 원본
     *          → ④ .gz(dumpfiles/ 우선, 없으면 루트): 캐시된 분석결과 originalFileSize > gzip ISIZE > .gz 길이
     */
    private long estimateUncompressedDumpSize(String safe) {
        // ① 분석 중 tmp 작업본 (압축 해제됨 — 가장 정확)
        File tmpFile = new File(analyzerService.getHeapDumpDirectory() + File.separator + "tmp", safe);
        if (tmpFile.exists()) return tmpFile.length();

        // ② dumpfiles/ 비압축 원본
        File dumpFile = new File(config.getDumpFilesDirectory(), safe);
        if (dumpFile.exists()) return dumpFile.length();

        // ③ legacy 루트 비압축 원본 (마이그레이션 호환)
        File legacyDump = new File(analyzerService.getHeapDumpDirectory(), safe);
        if (legacyDump.exists()) return legacyDump.length();

        // ④ 압축본만 존재 — 비압축 크기 추정
        File gzFile = new File(config.getDumpFilesDirectory(), safe + ".gz");
        if (!gzFile.exists()) gzFile = new File(analyzerService.getHeapDumpDirectory(), safe + ".gz");
        if (gzFile.exists()) {
            // (a) 이전 분석 결과에 기록된 비압축 원본 크기 (가장 정확)
            HeapAnalysisResult cached = analyzerService.getCachedResult(safe);
            if (cached != null && cached.getOriginalFileSize() > gzFile.length()) {
                return cached.getOriginalFileSize();
            }
            // (b) gzip ISIZE (마지막 4바이트, little-endian, 비압축 mod 2^32 — <4GB 정확)
            long isize = readGzipUncompressedSize(gzFile);
            if (isize > gzFile.length()) return isize;
            // (c) 최후: 압축 크기 (과소평가 가능하나 0보다 안전)
            return gzFile.length();
        }
        return 0;
    }

    /** gzip 파일의 마지막 4바이트 ISIZE(비압축 크기 mod 2^32) 읽기. 실패 시 0. */
    private long readGzipUncompressedSize(File gz) {
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(gz, "r")) {
            long len = raf.length();
            if (len < 4) return 0;
            raf.seek(len - 4);
            byte[] b = new byte[4];
            raf.readFully(b);
            return (b[0] & 0xFFL) | ((b[1] & 0xFFL) << 8) | ((b[2] & 0xFFL) << 16) | ((b[3] & 0xFFL) << 24);
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * 현재 세션의 CSRF 토큰 재발급 — 페이지 리로드 없이 갱신하기 위한 GET(검증 대상 아님).
     * 세션 만료 후 다른 탭/창에서 재로그인하면 **새 세션의 토큰이 발급**되므로, 열려 있던 페이지의
     * `<meta name="_csrf">` 는 옛 토큰이 되어 이후 모든 POST 가 계속 거부된다(작성 중이던 내용 유실).
     * 클라이언트는 재로그인 뒤 이 값을 받아 meta 를 갱신하고 저장을 재시도한다.
     * 미인증 상태면 SecurityConfig 의 /api/** EntryPoint 가 401 SESSION_EXPIRED 로 응답한다.
     */
    @GetMapping("/api/csrf")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> getCsrfToken(jakarta.servlet.http.HttpServletRequest request) {
        Object attr = request.getAttribute(org.springframework.security.web.csrf.CsrfToken.class.getName());
        Map<String, Object> resp = new LinkedHashMap<>();
        if (attr instanceof org.springframework.security.web.csrf.CsrfToken token) {
            resp.put("success", true);
            resp.put("token", token.getToken());
            resp.put("headerName", token.getHeaderName());
            resp.put("parameterName", token.getParameterName());
        } else {
            resp.put("success", false);
            resp.put("error", "CSRF 토큰을 확인할 수 없습니다.");
        }
        return ResponseEntity.ok(resp);
    }

    /**
     * 세션 keep-alive (2026-08-23) — 진행 중인 작업이 있는 동안 세션을 살려두기 위한 최소 요청.
     *
     * <p><b>왜 필요한가.</b> {@code LAST_ACCESS_TIME} 은 요청이 필터에 진입할 때 한 번 찍히고 commit 때
     * 저장된다. 즉 90분짜리 XHR 업로드나 35분짜리 MAT SSE({@code sse.emitter.timeout.minutes})는
     * <b>시작 시 1회만</b> 세션을 갱신한다. 지금까지는 배너의 60초 폴링이 이걸 완전히 가려주고 있었는데,
     * 유휴 시 폴링을 멈추도록 바꾸면 장시간 작업이 도중에 401 로 죽는다.
     * 그래서 {@code session-timeout.js} 의 활동 가드가 5분 주기로 이 엔드포인트를 친다.
     *
     * <p>{@code /api/system/status} 를 재사용하지 않는 이유: 그쪽은 디스크 stat 과 JVM 계측을 하므로
     * keep-alive 치고는 비싸고, 무엇보다 접속 로그에서 <b>목적이 드러나는 고유 URI</b>가 필요하다
     * (이 기능을 만들게 한 버그 자체가 access.log 분석으로 진단됐다).
     *
     * <p>인가는 {@code anyRequest().hasAnyRole("ADMIN","USER")} 에 걸리므로 SecurityConfig 변경 불필요.
     * GET 이라 CSRF 대상도 아니다. 미인증이면 EntryPoint 가 401 SESSION_EXPIRED 를 준다.
     */
    @GetMapping("/api/session/keepalive")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> sessionKeepAlive(jakarta.servlet.http.HttpServletRequest request) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        jakarta.servlet.http.HttpSession session = request.getSession(false);
        // 클라이언트가 만료 간격을 자가 교정할 수 있도록 세션의 실제 값을 돌려준다
        // (관리자가 타임아웃을 늘리면 열린 세션은 옛 값을 유지하고, 줄이면 열린 세션도 줄어든다 — SessionTimeoutEnforcer).
        resp.put("timeoutSeconds", session != null && session.getMaxInactiveInterval() > 0
                ? session.getMaxInactiveInterval()
                : SessionModelAdvice.DEFAULT_TIMEOUT_SECONDS);
        return ResponseEntity.ok(resp);
    }

    /** MAT 상태 문구에는 설치 경로가 들어 있다 — ADMIN 이 아니면 상태만(S6-009). */
    private static String matStatusFor(org.springframework.security.core.Authentication auth, boolean ready, String message) {
        return AuthUtil.isAdmin(auth) ? message : ready ? "Ready" : "Not available";
    }

    @GetMapping("/api/system/status")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> getSystemStatus(org.springframework.security.core.Authentication auth) {
        Map<String, Object> resp = new LinkedHashMap<>();

        resp.put("matCliReady", config.isMatCliReady());
        resp.put("matCliStatus", matStatusFor(auth, config.isMatCliReady(), config.getMatCliStatusMessage()));

        File dumpDir = new File(analyzerService.getHeapDumpDirectory());
        if (dumpDir.exists() && dumpDir.getTotalSpace() > 0) {
            long total = dumpDir.getTotalSpace();
            long usable = dumpDir.getUsableSpace();
            long used = total - usable;
            resp.put("diskUsedPercent", Math.round(used * 100.0 / total));
            resp.put("diskUsed", FormatUtils.formatBytes(used));
            resp.put("diskTotal", FormatUtils.formatBytes(total));
        }

        Runtime rt = Runtime.getRuntime();
        long jvmMax = rt.maxMemory();
        long jvmUsed = rt.totalMemory() - rt.freeMemory();
        resp.put("jvmUsedMb", jvmUsed / (1024 * 1024));
        resp.put("jvmMaxMb", jvmMax / (1024 * 1024));
        resp.put("jvmUsedPercent", Math.round(jvmUsed * 100.0 / jvmMax));

        resp.put("queueSize", analyzerService.getQueueSize());
        resp.put("currentAnalysis", analyzerService.getCurrentAnalysisFilename());

        // DB 상태(5초 캐시) — 배너 Database 행·전역 안내 스트립. 진짜 장애 때는 세션 필터가 먼저 죽어 이 응답 대신
        // /error 의 503 DB_UNAVAILABLE 이 나가므로 배너는 둘 다 본다(docs/DB_OUTAGE_DISPLAY_PLAN.md ①·④)
        com.heapdump.analyzer.service.DbHealthService.Snapshot db = dbHealth.snapshot();
        resp.put("dbUp", db.up());
        if (AuthUtil.isAdmin(auth)) resp.put("dbError", db.error());   // 드라이버 문구에 주소·계정이 들어간다(S6-009)
        resp.put("dbDownSince", db.downSince() != null ? db.downSince().toString() : null);

        // 관리자가 이 계정의 비밀번호를 초기화했으면 배너가 변경 모달(현재 + 새 + 확인)을 띄운다(2026-11-27).
        // DB 가 내려가 있으면 묻지 않는다 — 상태 응답 자체가 실패하면 배너의 DB 장애 표시까지 잃는다
        boolean pwChange = false;
        if (db.up() && userService != null && auth != null) {
            try {
                pwChange = userService.isPasswordChangeRequired(auth.getName());
            } catch (RuntimeException e) {
                logger.debug("[Status] 비밀번호 초기화 표시 조회 실패: {}", e.toString());
            }
        }
        resp.put("passwordChangeRequired", pwChange);

        return ResponseEntity.ok(resp);
    }

    @GetMapping("/api/mat/heap")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> getMatHeap() {
        Map<String, Object> resp = new LinkedHashMap<>();
        String heapStr = analyzerService.getMatHeapSizeString();
        long heapBytes = analyzerService.getMatHeapSize();
        resp.put("heapSize", heapStr != null ? heapStr : "unknown");
        resp.put("heapBytes", heapBytes);
        resp.put("heapFormatted", heapBytes > 0 ? FormatUtils.formatBytes(heapBytes) : "unknown");

        String xmsStr = analyzerService.getMatInitialHeapSizeString();
        long xmsBytes = analyzerService.getMatInitialHeapSize();
        resp.put("xmsSize", xmsStr != null ? xmsStr : "none");
        resp.put("xmsBytes", xmsBytes);
        resp.put("xmsFormatted", xmsBytes > 0 ? FormatUtils.formatBytes(xmsBytes) : "not set");

        try {
            com.sun.management.OperatingSystemMXBean osBean =
                    (com.sun.management.OperatingSystemMXBean) java.lang.management.ManagementFactory.getOperatingSystemMXBean();
            long physMem = osBean.getTotalPhysicalMemorySize();
            resp.put("physicalMemory", physMem);
            resp.put("physicalMemoryFormatted", FormatUtils.formatBytes(physMem));
        } catch (Exception e) {
            resp.put("physicalMemory", -1);
            resp.put("physicalMemoryFormatted", "unknown");
        }
        return ResponseEntity.ok(resp);
    }

    @PostMapping("/api/mat/heap")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> setMatHeap(
            @RequestParam String size,
            @RequestParam(required = false) String type,
            java.security.Principal principal) {
        Map<String, Object> resp = new LinkedHashMap<>();
        if (!size.matches("\\d+[mMgG]")) {
            resp.put("error", "잘못된 형식입니다. 예: 4096m, 8g");
            return ResponseEntity.badRequest().body(resp);
        }
        try {
            if ("xms".equalsIgnoreCase(type)) {
                analyzerService.setMatInitialHeapSize(size);
                resp.put("message", "MAT 초기 힙 메모리가 -Xms" + size + "으로 변경되었습니다.");
                logger.info("[Settings] action=mat-heap type=xms value={} by={}", size, AuthUtil.who(principal));
            } else {
                analyzerService.setMatHeapSize(size);
                resp.put("message", "MAT 최대 힙 메모리가 -Xmx" + size + "으로 변경되었습니다.");
                logger.info("[Settings] action=mat-heap type=xmx value={} by={}", size, AuthUtil.who(principal));
            }
            resp.put("heapSize", size);
            return ResponseEntity.ok(resp);
        } catch (IOException e) {
            resp.put("error", PublicErrors.text(logger, "설정 변경 실패", e));
            logger.error("[Settings] action=mat-heap FAILED type={} value={} by={} — {}",
                    "xms".equalsIgnoreCase(type) ? "xms" : "xmx", size, AuthUtil.who(principal), e.getMessage());
            return ResponseEntity.status(500).body(resp);
        }
    }

    @GetMapping("/api/disk/check")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> checkDisk() {
        Map<String, Object> resp = new LinkedHashMap<>();
        File dumpDir = new File(analyzerService.getHeapDumpDirectory());
        if (dumpDir.exists()) {
            long totalSpace = dumpDir.getTotalSpace();
            long usableSpace = dumpDir.getUsableSpace();
            double usagePercent = totalSpace > 0 ? (double)(totalSpace - usableSpace) / totalSpace * 100 : 0;
            resp.put("usagePercent", Math.round(usagePercent * 10) / 10.0);
            resp.put("totalSpace", FormatUtils.formatBytes(totalSpace));
            resp.put("usableSpace", FormatUtils.formatBytes(usableSpace));
            resp.put("usableSpaceBytes", usableSpace);
            resp.put("warning", usagePercent >= config.getDiskWarningUsagePercent());
        } else {
            resp.put("warning", false);
        }
        return ResponseEntity.ok(resp);
    }

    /**
     * 세션 무동작 만료 시간 — 분 단위(보안 조치 S2-006, 2026-12-19). 허용값은 {@link SessionTimeoutPolicy#ALLOWED_MINUTES}.
     * {@code hours} 는 바뀌기 전 화면을 열어 둔 브라우저용으로만 받는다(시간 × 60).
     *
     * <p>줄이면 <b>열려 있는 세션에도 바로</b> 적용한다(설정보다 긴 세션 행을 줄인다 — {@code SessionTimeoutEnforcer},
     * AUTH_SECURITY.md 함정 122). 늘리면 새로 로그인하는 세션부터다 — 열린 세션은 짧은 쪽을 유지한다.
     */
    @PostMapping("/api/settings/session-timeout")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> setSessionTimeout(@RequestParam(required = false) Integer minutes,
                                                                 @RequestParam(required = false) Integer hours,
                                                                 jakarta.servlet.http.HttpServletRequest request,
                                                                 java.security.Principal principal) {
        final int value = minutes != null ? minutes : (hours != null ? hours * 60 : -1);
        final int before = analyzerService.getSessionTimeoutMinutes();
        final int[] capped = {0};
        return applyValidatedSetting(() -> {
            boolean persisted = analyzerService.setSessionTimeoutMinutes(value);
            // 새 세션의 기본값 + 설정보다 긴 열린 세션(지금 이 관리자 세션 포함)을 줄인다
            capped[0] = sessionTimeoutEnforcer.onChanged(value, request.getSession(false));
            return persisted;
        }, resp -> {
            resp.put("sessionTimeoutMinutes", value);
            resp.put("cappedSessions", capped[0]);
            String head = "세션 타임아웃이 " + SessionTimeoutPolicy.label(value) + "으로 변경되었습니다. ";
            String tail;
            if (value > before) tail = "늘린 시간은 새로 로그인하는 세션부터 적용됩니다.";
            else if (value == before) tail = "";
            else if (capped[0] < 0) tail = "열려 있는 세션에는 1분 안에 적용됩니다.";
            else tail = "열려 있는 세션에도 바로 적용했습니다(" + capped[0] + "개 단축).";
            resp.put("message", (head + tail).trim());
            logger.info("[Settings] action=session-timeout value={}m before={}m openSessionsCapped={} by={}",
                    value, before, capped[0], AuthUtil.who(principal));
        });
    }

    @PostMapping("/api/settings/dashboard-detect-days")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> setDashboardDetectDays(@RequestParam int days,
                                                                      java.security.Principal principal) {
        return applyValidatedSetting(() -> analyzerService.setDashboardDetectDays(days), resp -> {
            resp.put("dashboardDetectDays", days);
            resp.put("message", "대시보드 탐지 기간이 " + days + "일로 변경되었습니다.");
            logger.info("[Settings] action=dashboard-detect-days value={} by={}", days, AuthUtil.who(principal));
        });
    }

    /**
     * 대시보드 Recent Files 표시 개수 — 5|10|15|20. 대시보드 부분 갱신(설정 주기) 또는 새로고침 때 적용된다.
     * ADMIN 전용·CSRF 보호는 {@code /api/settings/**} 접두 규칙이 그대로 덮는다.
     */
    @PostMapping("/api/settings/dashboard-recent-files")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> setDashboardRecentFiles(@RequestParam int count, java.security.Principal principal) {
        return applyValidatedSetting(() -> analyzerService.setDashboardHistoryMaxDisplay(count), resp -> {
            resp.put("dashboardHistoryMaxDisplay", count);
            resp.put("message", "대시보드 Recent Files 표시 개수가 " + count + "개로 변경되었습니다.");
            logger.info("[Settings] action=dashboard-recent-files count={} by={}", count, AuthUtil.who(principal));
        });
    }

    /**
     * 화면 자동 갱신 주기(초) — 대시보드·현황판 부분 갱신, 배너 System Status, 알림 벨. 10|30|60.
     * 열려 있는 페이지는 다시 열 때 적용된다(값은 페이지 렌더 시 window.UI_REFRESH_SECONDS 로 내려간다).
     */
    @PostMapping("/api/settings/ui-refresh-interval")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> setUiRefreshInterval(@RequestParam int seconds,
                                                                    java.security.Principal principal) {
        return applyValidatedSetting(() -> analyzerService.setUiRefreshIntervalSec(seconds), resp -> {
            resp.put("uiRefreshIntervalSec", seconds);
            resp.put("message", "화면 갱신 주기가 " + seconds + "초로 변경되었습니다. 열려 있는 페이지는 다시 열 때 적용됩니다.");
            logger.info("[Settings] action=ui-refresh-interval value={}s by={}", seconds, AuthUtil.who(principal));
        });
    }

    /**
     * Dominator Refs 사전계산 시간 예산(초).
     * 항목당 MAT 쿼리 2회(약 6초)라 top-n 30 전량에는 190초 이상 필요 — 예산을 넘기면 거기까지만
     * 저장하고 나머지는 항목 클릭 시 lazy 조회된다. 다음 분석부터 적용.
     */
    @PostMapping("/api/settings/dominator-precompute-budget")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> setDominatorPrecomputeBudget(@RequestParam long seconds,
                                                                            java.security.Principal principal) {
        return applyValidatedSetting(() -> analyzerService.setDominatorRefsPrecomputeBudgetSeconds(seconds), resp -> {
            resp.put("dominatorRefsPrecomputeBudgetSeconds", seconds);
            resp.put("message", "Dominator Refs 사전계산 시간이 " + seconds + "초로 변경되었습니다. 다음 분석부터 적용됩니다.");
            logger.info("[Settings] action=dominator-precompute-budget value={}s by={}", seconds, AuthUtil.who(principal));
        });
    }

    /** USER 도 부르는 조회 API — LLM 키의 마스킹 문자열은 ADMIN 응답에만 싣는다(보안 조사 S5-006). */
    @GetMapping("/api/settings")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> getSettings(org.springframework.security.core.Authentication authentication) {
        // USER 도 읽는 API 다 — 주소·경로·계정·버전은 ADMIN 응답에만 싣는다(S5-006·S6-009, 함정 153)
        final boolean admin = AuthUtil.isAdmin(authentication);
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("keepUnreachableObjects", analyzerService.isKeepUnreachableObjects());
        if (admin) settings.put("heapDumpDirectory", analyzerService.getHeapDumpDirectory());
        settings.put("cachedResults",          analyzerService.getCachedResultCount());
        settings.put("allowAllExtensions",     analyzerService.isAllowAllExtensions());
        settings.put("sessionTimeoutMinutes",  analyzerService.getSessionTimeoutMinutes());
        settings.put("dashboardDetectDays",    analyzerService.getDashboardDetectDays());
        settings.put("uiRefreshIntervalSec",   analyzerService.getUiRefreshIntervalSec());
        settings.put("dashboardHistoryMaxDisplay", analyzerService.getDashboardHistoryMaxDisplay());
        settings.put("dominatorRefsPrecomputeBudgetSeconds", config.getDominatorRefsPrecomputeBudgetSeconds());

        long maxUploadBytes = analyzerService.getMaxUploadSizeBytes();
        settings.put("maxUploadSizeBytes",     maxUploadBytes);
        settings.put("maxUploadSizeGb",        maxUploadBytes / (1024L * 1024 * 1024));
        settings.put("maxUploadSizeFormatted", FormatUtils.formatBytes(maxUploadBytes));
        settings.put("maxUploadLimitBytes",    com.heapdump.analyzer.service.HeapDumpAnalyzerService.MAX_UPLOAD_LIMIT_BYTES);

        // System info (JVM runtime only — no OS/vendor details)
        Map<String, Object> system = new LinkedHashMap<>();
        if (admin) system.put("javaVersion", System.getProperty("java.version"));
        Runtime rt = Runtime.getRuntime();
        system.put("jvmMaxMemory",     FormatUtils.formatBytes(rt.maxMemory()));
        system.put("jvmTotalMemory",   FormatUtils.formatBytes(rt.totalMemory()));
        system.put("jvmFreeMemory",    FormatUtils.formatBytes(rt.freeMemory()));
        system.put("jvmUsedMemory",    FormatUtils.formatBytes(rt.totalMemory() - rt.freeMemory()));
        system.put("availableProcessors", rt.availableProcessors());
        settings.put("system", system);

        // Disk info (usage percentages only — no absolute capacity)
        Map<String, Object> disk = new LinkedHashMap<>();
        File dumpDir = new File(analyzerService.getHeapDumpDirectory());
        if (dumpDir.exists()) {
            disk.put("totalSpace",  FormatUtils.formatBytes(dumpDir.getTotalSpace()));
            disk.put("freeSpace",   FormatUtils.formatBytes(dumpDir.getUsableSpace()));
            disk.put("usableSpace", FormatUtils.formatBytes(dumpDir.getUsableSpace()));
            long used = dumpDir.getTotalSpace() - dumpDir.getUsableSpace();
            disk.put("usedSpace",   FormatUtils.formatBytes(used));
            disk.put("usedPercent", dumpDir.getTotalSpace() > 0
                    ? Math.round(used * 100.0 / dumpDir.getTotalSpace()) : 0);
        }
        settings.put("disk", disk);

        // MAT CLI status (ready/status only — path 는 ADMIN 만)
        Map<String, Object> mat = new LinkedHashMap<>();
        if (admin) mat.put("path", analyzerService.getMatCliPath());
        mat.put("ready",      analyzerService.isMatCliReady());
        mat.put("statusMessage", matStatusFor(authentication, analyzerService.isMatCliReady(), analyzerService.getMatCliStatusMessage()));
        String matHeapStr = analyzerService.getMatHeapSizeString();
        long matHeapBytes = analyzerService.getMatHeapSize();
        mat.put("heapSize", matHeapStr != null ? matHeapStr : "unknown");
        mat.put("heapBytes", matHeapBytes);
        mat.put("heapFormatted", matHeapBytes > 0 ? FormatUtils.formatBytes(matHeapBytes) : "unknown");
        String matXmsStr = analyzerService.getMatInitialHeapSizeString();
        long matXmsBytes = analyzerService.getMatInitialHeapSize();
        mat.put("xmsSize", matXmsStr != null ? matXmsStr : "none");
        mat.put("xmsBytes", matXmsBytes);
        mat.put("xmsFormatted", matXmsBytes > 0 ? FormatUtils.formatBytes(matXmsBytes) : "not set");
        settings.put("mat", mat);

        // File stats
        List<HeapDumpFile> files = analyzerService.listFiles();
        Map<String, Object> fileStats = new LinkedHashMap<>();
        fileStats.put("totalFiles", files.size());
        long originalBytes = files.stream().mapToLong(HeapDumpFile::getSize).sum();
        long diskBytes = files.stream()
            .mapToLong(f -> f.isCompressed() && f.getCompressedSize() > 0 ? f.getCompressedSize() : f.getSize())
            .sum();
        fileStats.put("totalSize", FormatUtils.formatBytes(originalBytes));
        fileStats.put("diskSize", FormatUtils.formatBytes(diskBytes));
        fileStats.put("analyzedCount", files.stream()
                .filter(f -> analyzerService.getCachedResult(f.getName()) != null)
                .count());
        settings.put("files", fileStats);

        // LLM 설정
        Map<String, Object> llm = new LinkedHashMap<>();
        llm.put("enabled", llmConfig.isLlmEnabled());
        llm.put("provider", llmConfig.getLlmProvider());
        if (admin) llm.put("apiUrl", llmConfig.getLlmApiUrl());
        llm.put("model", llmConfig.getLlmModel());
        llm.put("apiKeySet", llmConfig.isLlmApiKeySet());
        if (admin) llm.put("apiKeyMasked", llmConfig.getLlmApiKeyMasked());
        llm.put("apiKeyHealthy", llmConfig.isLlmApiKeyHealthy());
        llm.put("apiKeyIssue", llmConfig.getLlmApiKeyIssue());
        llm.put("maxInputTokens", llmConfig.getLlmMaxInputTokens());
        llm.put("maxOutputTokens", llmConfig.getLlmMaxOutputTokens());
        llm.put("availableProviders", Arrays.asList("claude", "gpt", "genspark", "custom"));
        llm.put("providerModels", LlmModelCatalog.byProvider());
        llm.put("chatSystemPrompt", llmConfig.getLlmChatSystemPrompt());
        llm.put("chatRestoreIncludeHistory", llmConfig.isLlmChatRestoreIncludeHistory());
        llm.put("sslVerify", llmConfig.isLlmSslVerify());
        llm.put("fileAttachEnabled", llmConfig.isLlmFileAttachEnabled());
        llm.put("fileAttachCapable", llmConfig.isFileAttachCapable());
        Map<String, Object> rateLimit = new LinkedHashMap<>();
        rateLimit.put("enabled", llmRateLimitService.isLlmRateLimitEnabled());
        rateLimit.put("perSecond", llmRateLimitService.getLlmRateLimitPerSecond());
        rateLimit.put("perMinute", llmRateLimitService.getLlmRateLimitPerMinute());
        rateLimit.put("perDay", llmRateLimitService.getLlmRateLimitPerDay());
        rateLimit.put("concurrent", llmRateLimitService.getLlmRateLimitConcurrent());
        llm.put("rateLimit", rateLimit);
        settings.put("llm", llm);

        // Database 정보
        Map<String, Object> db = new LinkedHashMap<>();
        try {
            String dbUrl = dataSourceProperties.getUrl() != null ? dataSourceProperties.getUrl() : "";
            String dbUser = dataSourceProperties.getUsername() != null ? dataSourceProperties.getUsername() : "";
            String dbHost = "-", dbPort = "3306", dbName = "-";
            Matcher m = DB_URL_PATTERN.matcher(dbUrl);
            if (m.find()) {
                dbHost = m.group(1);
                if (m.group(2) != null) dbPort = m.group(2);
                dbName = m.group(3);
            }
            if (admin) {
                db.put("host", dbHost);
                db.put("port", dbPort);
                db.put("database", dbName);
                db.put("username", dbUser);
            }
            boolean connected = false;
            String dbVersion = "-";
            long historyCount = 0;
            try (java.sql.Connection conn = dataSource.getConnection()) {
                connected = conn.isValid(3);
                java.sql.DatabaseMetaData meta = conn.getMetaData();
                dbVersion = meta.getDatabaseProductName() + " " + meta.getDatabaseProductVersion();
                historyCount = analyzerService.getAnalysisHistoryRepository().count();
            } catch (Exception ex) {
                dbVersion = "Connection failed";
            }
            db.put("connected", connected);
            if (admin) db.put("version", dbVersion);
            db.put("historyCount", historyCount);
        } catch (Exception e) {
            db.put("connected", false);
            if (admin) db.put("version", "Error");
        }
        settings.put("database", db);

        // 로그인 2차인증 설정 (secret 값 미노출) — 관리자 OTP 정책·SSO 주소가 들어 있어 ADMIN 만(S6-009)
        if (!admin) return ResponseEntity.ok(settings);
        Map<String, Object> twoFactor = new LinkedHashMap<>();
        twoFactor.put("mode", twoFactorConfig.getTwoFactorMode());
        twoFactor.put("adminPolicy", twoFactorConfig.getTwoFactorAdminPolicy());
        twoFactor.put("ssoEndpointUrl", twoFactorConfig.getSsoEndpointUrl());
        twoFactor.put("ssoClientId", twoFactorConfig.getSsoClientId());
        twoFactor.put("ssoRedirectUri", twoFactorConfig.getSsoRedirectUri());
        twoFactor.put("ssoClientSecretSet", twoFactorConfig.isSsoClientSecretSet());
        twoFactor.put("ssoConfigured", twoFactorConfig.isSsoConfigured());
        settings.put("twoFactor", twoFactor);

        return ResponseEntity.ok(settings);
    }
}
