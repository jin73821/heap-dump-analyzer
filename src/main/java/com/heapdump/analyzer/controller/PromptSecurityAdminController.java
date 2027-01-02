package com.heapdump.analyzer.controller;

import com.heapdump.analyzer.service.HeapDumpAnalyzerService;
import com.heapdump.analyzer.service.promptsecurity.PromptSecurityService;
import com.heapdump.analyzer.util.AuthUtil;
import com.heapdump.analyzer.util.SecretMask;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 사내 Prompt Security 연동 관리 API — ADMIN 전용 (2026-12-21).
 *
 * <p>경로가 {@code /api/admin/**} 아래라 {@code SecurityConfig} 의 ADMIN 매처와 CSRF 보호에 그대로 들어간다
 * ({@code LlmGuardAdminController} 와 같은 방식 — SecurityConfig 를 고치지 않는다). 클래스에 {@code @PreAuthorize} 를 겹쳐 둔다.
 *
 * <p>⚠ APP-ID 값은 응답·로그에 싣지 않는다 — 응답은 {@link SecretMask#key} 마스킹만, 감사 로그는 바뀐 항목 이름만.
 * <p>APP-ID 입력 규약(RAG 시크릿 칸과 같다): 빈 값 = 유지(서버 주소가 바뀌면 400 — S8-010), {@code clearAppId:true} = 삭제, 그 밖 = 새 값.
 * 마스킹 문자열({@code ****…})을 그대로 돌려보내면 새 값으로 받지 않는다.
 * <p>동작 모드(PROTECT/DETECT)는 조회만 된다 — properties 전용이라 본문에 {@code mode} 가 있으면 400(2026-12-29).
 */
@RestController
@RequestMapping("/api/admin/prompt-security")
@PreAuthorize("hasRole('ADMIN')")
public class PromptSecurityAdminController {

    private static final Logger logger = LoggerFactory.getLogger(PromptSecurityAdminController.class);

    private final PromptSecurityService ps;
    private final HeapDumpAnalyzerService analyzerService;

    public PromptSecurityAdminController(PromptSecurityService ps, HeapDumpAnalyzerService analyzerService) {
        this.ps = ps;
        this.analyzerService = analyzerService;
    }

    @GetMapping("/settings")
    public Map<String, Object> getSettings() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("success", true);
        m.put("active", ps.isActive());
        m.put("enabled", ps.isEnabled());
        m.put("mode", ps.getMode().name());
        m.put("protectUrl", ps.getProtectUrl());
        m.put("fileUrl", ps.getFileUrl());
        m.put("appIdSet", ps.isAppIdSet());
        m.put("appIdHealthy", ps.isAppIdHealthy());
        m.put("appIdIssue", ps.getAppIdIssue());
        m.put("appIdMasked", ps.getAppIdMasked());
        m.put("checkPrompt", ps.isCheckPrompt());
        m.put("checkResponse", ps.isCheckResponse());
        m.put("checkFile", ps.isCheckFile());
        m.put("failOpen", ps.isFailOpen());
        m.put("connectTimeoutSeconds", ps.getConnectTimeoutSeconds());
        m.put("readTimeoutSeconds", ps.getReadTimeoutSeconds());
        m.put("fileMaxWaitSeconds", ps.getFileMaxWaitSeconds());
        m.put("fileMaxWaitCapSeconds", PromptSecurityService.FILE_MAX_WAIT_CAP_SECONDS);
        m.put("filePolicyName", ps.getFilePolicyName());
        m.put("sslVerify", ps.isSslVerify());
        m.put("defaultProtectUrl", PromptSecurityService.DEFAULT_PROTECT_URL);
        m.put("defaultFileUrl", PromptSecurityService.DEFAULT_FILE_URL);
        return m;
    }

    @PostMapping("/settings")
    public ResponseEntity<Map<String, Object>> saveSettings(@RequestBody Map<String, Object> body,
                                                            Authentication authentication) {
        PromptSecurityService.Settings s;
        try {
            s = parse(body, true);
        } catch (IllegalArgumentException e) {
            return bad("INVALID_SETTINGS", e.getMessage());
        }
        String err = PromptSecurityService.validate(s);
        if (err != null) return bad("INVALID_SETTINGS", err);
        if (s.enabled && s.appId == null && !ps.isAppIdSet()) {
            return bad("NO_APP_ID", "사용하려면 APP-ID 를 입력하세요.");
        }
        if (s.enabled && "".equals(s.appId)) {
            return bad("NO_APP_ID", "사용 중에는 APP-ID 를 지울 수 없습니다. 먼저 사용을 끄세요.");
        }
        List<String> changed = changedFields(ps.currentSettings(), s);
        boolean persisted;
        try {
            persisted = analyzerService.setPromptSecuritySettings(s);
        } catch (PromptSecurityService.AppIdReentryRequiredException e) {
            logger.warn("[PromptSecurity] action=settings-update result=REJECTED reason=app-id-reentry-required by={}",
                    AuthUtil.who(authentication));
            return bad(PromptSecurityService.CODE_APP_ID_REENTRY, e.getMessage());
        } catch (IllegalArgumentException e) {
            return bad("INVALID_SETTINGS", e.getMessage());
        }
        logger.info("[PromptSecurity] action=settings-update enabled={} mode={} fields={} persisted={} by={}",
                s.enabled, ps.getMode(), changed, persisted, AuthUtil.who(authentication));
        Map<String, Object> m = getSettings();
        m.put("persisted", persisted);
        if (!persisted) m.put("warning", "설정은 적용됐지만 settings.json 기록에 실패했습니다. 재기동하면 이전 값으로 돌아갑니다.");
        return ResponseEntity.ok(m);
    }

    /** 저장 전 폼 값으로 {@code /api/protect} 1회 호출. 탐지 이력에 남기지 않는다. */
    @PostMapping("/test")
    public ResponseEntity<Map<String, Object>> test(@RequestBody Map<String, Object> body,
                                                    Authentication authentication) {
        PromptSecurityService.Settings s;
        try {
            s = parse(body, false);
        } catch (IllegalArgumentException e) {
            return bad("INVALID_SETTINGS", e.getMessage());
        }
        Object t = body.get("text");
        String text = t instanceof String ? (String) t : null;
        Map<String, Object> m = ps.testConnection(s, text, AuthUtil.who(authentication));
        return ResponseEntity.ok(m);
    }

    // ── 입력 해석 ─────────────────────────────────────────────────

    /**
     * 요청 본문 → 설정. 빠진 항목은 현재 값. 형식이 틀리면 IllegalArgumentException.
     * @param forSave 저장이면 {@code clearAppId} 를 본다(시험은 지우기를 쓰지 않는다)
     */
    static PromptSecurityService.Settings parse(Map<String, Object> body, PromptSecurityService.Settings base,
                                                boolean forSave) {
        PromptSecurityService.Settings s = base;
        s.enabled = bool(body, "enabled", s.enabled);
        if (body.containsKey("mode")) {
            throw new IllegalArgumentException("동작 모드는 화면에서 바꿀 수 없습니다. "
                    + "application.properties 의 prompt-security.mode 로 정합니다. 화면을 새로고침한 뒤 다시 시도하세요.");
        }
        s.protectUrl = str(body, "protectUrl", s.protectUrl);
        s.fileUrl = str(body, "fileUrl", s.fileUrl);
        s.checkPrompt = bool(body, "checkPrompt", s.checkPrompt);
        s.checkResponse = bool(body, "checkResponse", s.checkResponse);
        s.checkFile = bool(body, "checkFile", s.checkFile);
        s.failOpen = bool(body, "failOpen", s.failOpen);
        s.connectTimeoutSeconds = integer(body, "connectTimeoutSeconds", s.connectTimeoutSeconds);
        s.readTimeoutSeconds = integer(body, "readTimeoutSeconds", s.readTimeoutSeconds);
        s.fileMaxWaitSeconds = integer(body, "fileMaxWaitSeconds", s.fileMaxWaitSeconds);
        s.filePolicyName = str(body, "filePolicyName", s.filePolicyName == null ? "" : s.filePolicyName);
        s.sslVerify = bool(body, "sslVerify", s.sslVerify);

        s.appId = null;   // 유지
        if (forSave && Boolean.TRUE.equals(body.get("clearAppId"))) {
            s.appId = "";
        } else if (body.get("appId") instanceof String) {
            String v = ((String) body.get("appId")).trim();
            if (!v.isEmpty() && !v.startsWith(SecretMask.HIDDEN) && !SecretMask.CORRUPTED.equals(v)) s.appId = v;
        } else if (body.containsKey("appId") && body.get("appId") != null) {
            throw new IllegalArgumentException("appId 는 문자열이어야 합니다.");
        }
        return s;
    }

    private PromptSecurityService.Settings parse(Map<String, Object> body, boolean forSave) {
        if (body == null) throw new IllegalArgumentException("요청 본문이 비어 있습니다.");
        return parse(body, ps.currentSettings(), forSave);
    }

    /** 감사 로그용 — 바뀐 항목 이름만(값, 특히 APP-ID 는 남기지 않는다). */
    static List<String> changedFields(PromptSecurityService.Settings a, PromptSecurityService.Settings b) {
        List<String> out = new ArrayList<>();
        if (a.enabled != b.enabled) out.add("enabled");
        if (!Objects.equals(a.protectUrl, b.protectUrl == null ? null : b.protectUrl.trim())) out.add("protectUrl");
        if (!Objects.equals(a.fileUrl, b.fileUrl == null ? null : b.fileUrl.trim())) out.add("fileUrl");
        if (b.appId != null) out.add(b.appId.isEmpty() ? "appId(cleared)" : "appId");
        if (a.checkPrompt != b.checkPrompt) out.add("checkPrompt");
        if (a.checkResponse != b.checkResponse) out.add("checkResponse");
        if (a.checkFile != b.checkFile) out.add("checkFile");
        if (a.failOpen != b.failOpen) out.add("failOpen");
        if (a.connectTimeoutSeconds != b.connectTimeoutSeconds) out.add("connectTimeoutSeconds");
        if (a.readTimeoutSeconds != b.readTimeoutSeconds) out.add("readTimeoutSeconds");
        if (a.fileMaxWaitSeconds != b.fileMaxWaitSeconds) out.add("fileMaxWaitSeconds");
        if (!Objects.equals(a.filePolicyName, b.filePolicyName == null ? "" : b.filePolicyName.trim())) out.add("filePolicyName");
        if (a.sslVerify != b.sslVerify) out.add("sslVerify");
        return out;
    }

    private static boolean bool(Map<String, Object> body, String key, boolean cur) {
        if (!body.containsKey(key)) return cur;
        Object v = body.get(key);
        if (!(v instanceof Boolean)) throw new IllegalArgumentException(key + " 는 true/false 여야 합니다.");
        return (Boolean) v;
    }

    private static int integer(Map<String, Object> body, String key, int cur) {
        if (!body.containsKey(key)) return cur;
        Object v = body.get(key);
        if (v instanceof Number && ((Number) v).doubleValue() == Math.rint(((Number) v).doubleValue())) {
            return ((Number) v).intValue();
        }
        if (v instanceof String && ((String) v).trim().matches("\\d{1,6}")) return Integer.parseInt(((String) v).trim());
        throw new IllegalArgumentException(key + " 는 정수여야 합니다.");
    }

    private static String str(Map<String, Object> body, String key, String cur) {
        if (!body.containsKey(key)) return cur;
        Object v = body.get(key);
        if (v == null) return "";
        if (!(v instanceof String)) throw new IllegalArgumentException(key + " 는 문자열이어야 합니다.");
        return ((String) v).trim();
    }

    private static ResponseEntity<Map<String, Object>> bad(String code, String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("success", false);
        m.put("errorCode", code);
        m.put("error", msg);
        return ResponseEntity.badRequest().body(m);
    }
}
