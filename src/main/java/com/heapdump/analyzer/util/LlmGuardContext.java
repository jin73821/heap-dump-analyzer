package com.heapdump.analyzer.util;

import com.heapdump.analyzer.service.LoginHistoryRecorder;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;

/**
 * LLM Guard 기록용 요청 맥락(기능·URI·클라이언트 IP) + 직전 출력 가림 결과 (2026-11-26).
 *
 * <p>바인딩이 없으면 {@link RequestContextHolder} 에서 값을 읽고 URI 로 기능을 정한다 — 그래서
 * 요청 스레드에서 끝나는 동기 JSON 경로는 컨트롤러를 고치지 않아도 된다.
 *
 * <p>⚠ <b>SSE 2곳</b>은 별도 스레드에서 LLM 을 부르므로 RequestContextHolder 가 비어 있다.
 * 요청 스레드에서 {@link #capture()} 하고, 스레드 <b>첫 줄에서 {@link #bind}</b>,
 * {@code finally} 에서 {@link #clear()} 할 것. (사용자 식별은 기존 {@code DelegatingSecurityContextRunnable} 이 맡는다 — 함정 31.)
 *
 * <p><b>Prompt Security "이미 검사함" 표지</b>(2026-12-21) — 채팅 컨트롤러가 저장 전에 PS 로 검사한 문구의 sha256 을
 * {@link #markPromptScreened} 로 <b>요청 속성</b>에 남기고, 같은 요청의 게이트({@code LlmConfigService})가
 * {@link #isPromptScreened} 로 확인해 같은 문구를 다시 보내지 않는다. 스트림 스레드에는 {@link #capture()} 스냅샷이 실어 간다.
 * ⚠ raw ThreadLocal 에 두지 말 것 — 게이트에 닿지 못한 요청(호출량 거부 등)의 표지가 Tomcat 스레드에 남아
 * 다음 요청이 검사 없이 지나간다. 요청 속성은 요청과 함께 사라진다.
 */
public final class LlmGuardContext {

    private static final Logger logger = LoggerFactory.getLogger(LlmGuardContext.class);

    /** 불변 스냅샷. */
    public static final class Snapshot {
        private final String feature;
        private final String requestUri;
        private final String clientIp;
        /** PS 로 이미 검사한 프롬프트의 sha256(없으면 null). */
        private final String screenedPromptHash;

        public Snapshot(String feature, String requestUri, String clientIp) {
            this(feature, requestUri, clientIp, null);
        }

        public Snapshot(String feature, String requestUri, String clientIp, String screenedPromptHash) {
            this.feature = feature;
            this.requestUri = requestUri;
            this.clientIp = clientIp;
            this.screenedPromptHash = screenedPromptHash;
        }

        public String feature()    { return feature; }
        public String requestUri() { return requestUri; }
        public String clientIp()   { return clientIp; }
        public String screenedPromptHash() { return screenedPromptHash; }
    }

    /** 요청 속성 이름 — PS 로 이미 검사한 프롬프트 해시. */
    static final String ATTR_PS_SCREENED = LlmGuardContext.class.getName() + ".psScreened";

    private static final Snapshot EMPTY = new Snapshot("system", null, null);

    private static final ThreadLocal<Snapshot> BOUND = new ThreadLocal<>();
    /** 바인딩과 무관하게 동작 — 스트림 onDone 이 같은 스레드의 컨트롤러 콜백에 넘겨 준다. */
    private static final ThreadLocal<Map<String, Object>> LAST_OUTPUT_GUARD = new ThreadLocal<>();
    /** 직전 스트림의 Prompt Security 신호({@code responseModified} 등) — LAST_OUTPUT_GUARD 와 같은 방식. */
    private static final ThreadLocal<Map<String, Object>> LAST_PROMPT_SECURITY = new ThreadLocal<>();

    private LlmGuardContext() {}

    /** 요청 스레드에서 호출 — 현재 바인딩, 없으면 현재 HTTP 요청에서 만든 스냅샷. */
    public static Snapshot capture() {
        Snapshot b = BOUND.get();
        if (b != null) return b;
        try {
            RequestAttributes ra = RequestContextHolder.getRequestAttributes();
            if (ra instanceof ServletRequestAttributes) {
                HttpServletRequest req = ((ServletRequestAttributes) ra).getRequest();
                String uri = req.getRequestURI();
                Object screened = ra.getAttribute(ATTR_PS_SCREENED, RequestAttributes.SCOPE_REQUEST);
                return new Snapshot(featureOf(uri), truncate(uri, 255),
                        truncate(LoginHistoryRecorder.extractIp(req), 45),
                        screened instanceof String ? (String) screened : null);
            }
        } catch (RuntimeException e) {
            logger.debug("[LlmGuard] 요청 맥락 조회 실패 — system 으로 기록: {}", e.toString());
        }
        return EMPTY;
    }

    public static void bind(Snapshot s) {
        if (s != null) BOUND.set(s);
    }

    public static void clear() {
        BOUND.remove();
        LAST_OUTPUT_GUARD.remove();
        LAST_PROMPT_SECURITY.remove();
    }

    // ── Prompt Security "이미 검사함" 표지 ─────────────────────────

    /**
     * 요청 스레드에서 호출 — 이 요청에서 PS 로 검사를 마친(가렸다면 가린) 프롬프트를 표시한다.
     * 요청 속성이 없는 스레드(스트림·배경)에서는 바인딩된 스냅샷을 바꿔 끼운다. 둘 다 없으면 아무것도 하지 않는다
     * (게이트가 다시 검사한다 — 안전한 쪽).
     */
    public static void markPromptScreened(String text) {
        if (text == null) return;
        String h = sha256Hex(text);
        try {
            RequestAttributes ra = RequestContextHolder.getRequestAttributes();
            if (ra != null) {
                ra.setAttribute(ATTR_PS_SCREENED, h, RequestAttributes.SCOPE_REQUEST);
                return;
            }
        } catch (RuntimeException e) {
            logger.debug("[PromptSecurity] 요청 속성 기록 실패 — 바인딩 스냅샷으로 시도: {}", e.toString());
        }
        Snapshot b = BOUND.get();
        if (b != null) BOUND.set(new Snapshot(b.feature, b.requestUri, b.clientIp, h));
    }

    /** 같은 요청에서 이 문구를 PS 로 이미 검사했는가. 바인딩 스냅샷 → 요청 속성 순으로 본다. */
    public static boolean isPromptScreened(String text) {
        if (text == null) return false;
        String expected = capture().screenedPromptHash();
        return expected != null && MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.US_ASCII), sha256Hex(text).getBytes(StandardCharsets.US_ASCII));
    }

    public static void setLastPromptSecurity(Map<String, Object> signal) {
        if (signal == null) LAST_PROMPT_SECURITY.remove();
        else LAST_PROMPT_SECURITY.set(signal);
    }

    /** 직전 스트림의 PS 신호(없으면 null). 읽으면 지워진다. */
    public static Map<String, Object> takeLastPromptSecurity() {
        Map<String, Object> g = LAST_PROMPT_SECURITY.get();
        LAST_PROMPT_SECURITY.remove();
        return g;
    }

    private static String sha256Hex(String s) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(h.length * 2);
            for (byte b : h) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 미지원", e);
        }
    }

    public static void setLastOutputGuard(Map<String, Object> guard) {
        if (guard == null) LAST_OUTPUT_GUARD.remove();
        else LAST_OUTPUT_GUARD.set(guard);
    }

    /** 직전 스트림의 출력 가림 결과(없으면 null). 읽으면 지워진다. */
    public static Map<String, Object> takeLastOutputGuard() {
        Map<String, Object> g = LAST_OUTPUT_GUARD.get();
        LAST_OUTPUT_GUARD.remove();
        return g;
    }

    /** URI → 기능 이름. 기록·통계 표시용이라 정밀할 필요는 없다. */
    public static String featureOf(String uri) {
        if (uri == null) return "system";
        if (uri.startsWith("/api/ai-chat/")) return "chat";
        if (uri.startsWith("/api/llm/chat")) return "heap-chat";
        if (uri.startsWith("/api/llm/compare/")) return "compare-ai";
        if (uri.startsWith("/api/llm/")) return "heap-ai";
        if (uri.startsWith("/api/gc-log/")) return "gc-ai";
        if (uri.startsWith("/api/thread-dump/heap/")) return "heap-thread-ai";
        if (uri.startsWith("/api/thread-dump/")) return "thread-ai";
        if (uri.startsWith("/api/core-dump/")) return "core-ai";
        if (uri.startsWith("/api/sosreport/")) return "sos-ai";
        if (uri.startsWith("/api/admin/llm-guard/")) return "admin-test";
        if (uri.startsWith("/api/admin/prompt-security/")) return "admin-test";
        return "other";
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}
