package com.heapdump.analyzer.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * 계정 변경으로 끊은 세션의 '끊긴 이유' 를 잠시 기억한다 (2026-12-13, S2-002 후속).
 *
 * <p>세션을 지우면 그 쿠키로 오는 다음 요청은 그냥 미인증이라, 사용자는 "세션이 만료되어…" 라는 일반 문구를 보고
 * 오래 안 써서 끊긴 줄 안다. 그래서 {@link UserSessionService#terminateAllFor} 가 세션을 지우기 <b>전에</b>
 * 세션 ID → 이유 코드를 여기 넣고, 미인증 진입점({@code SecurityConfig})이 쿠키의 세션 ID 로 찾아
 * API 는 401 본문의 {@code ended}·{@code error}, 화면은 {@code /login?ended=코드} 로 알린다.
 *
 * <p>메모리에만 둔다 — 앱을 재기동하면 잊고 일반 만료 문구로 돌아간다. 꺼내도 지우지 않는다(같은 쿠키로 동시에 오는
 * 배너 폴링·화면 이동이 모두 같은 문구를 받게). 보관 7일·최대 {@value #MAX_ENTRIES}건. 지운 세션이라 ID 를 다시 쓸 수
 * 없지만 그래도 로그에는 남기지 않는다(AUTH_SECURITY.md 함정 2).
 *
 * <p>URL 에는 문구가 아니라 코드만 싣는다 — 로그인 화면은 {@link #messageOf} 로 이 클래스의 고정 문구만 보여 준다.
 */
@Component
public class EndedSessionRegistry {

    private static final Logger logger = LoggerFactory.getLogger(EndedSessionRegistry.class);

    static final long TTL_MS = 7L * 24 * 60 * 60 * 1000;
    static final int MAX_ENTRIES = 10_000;

    public static final String ROLE = "role";
    public static final String DISABLED = "disabled";
    public static final String PASSWORD = "password";
    public static final String OTP = "otp";
    public static final String DELETED = "deleted";
    /** 동시 로그인 제한(2026-12-14) — 같은 계정이 다른 곳에서 로그인을 끝내 이 세션이 밀려났다. */
    public static final String CONCURRENT = "concurrent";

    /** 현재 비밀번호를 연속으로 틀려 끊은 세션 (S2-010, {@link CurrentPasswordGuard}). */
    public static final String PASSWORD_CHECK = "pwcheck";

    /** 코드 → 로그인 화면·API 401 에 보일 문구 (2026-12-13 사용자 지정 문구 5종 + 12-14 동시 로그인). */
    private static final Map<String, String> MESSAGES = Map.of(
            ROLE, "계정의 역할이 변경되었습니다. 재로그인 하세요.",
            DISABLED, "계정이 비활성화 되었습니다. 관리자에게 문의하세요.",
            PASSWORD, "비밀번호가 수정/초기화 되었습니다. 재로그인 하세요.",
            OTP, "OTP 인증정보가 초기화 되었습니다. 재로그인 하세요.",
            PASSWORD_CHECK, "현재 비밀번호를 여러 번 잘못 입력하여 접속이 종료되었습니다. 다시 로그인하세요.",
            DELETED, "계정이 삭제 되었습니다. 관리자에게 문의하세요.",
            CONCURRENT, "다른 곳에서 같은 계정으로 로그인하여 접속이 종료되었습니다. 본인이 아니면 비밀번호를 변경하세요.");

    private record Entry(String code, long expiresAt) { }

    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private final LongSupplier clock;

    public EndedSessionRegistry() {
        this(System::currentTimeMillis);
    }

    EndedSessionRegistry(LongSupplier clock) {
        this.clock = clock;
    }

    /**
     * {@link UserSessionService#terminateAllFor} 의 감사 사유 → 사용자에게 보일 코드. 본인이 다른 곳에서 바꾼 경우도
     * 같은 문구를 쓴다(다른 브라우저 쪽에서 보면 이유가 같다). 이유를 알리지 않는 사유는 {@code null}.
     */
    public static String codeFor(String reason) {
        if (reason == null) return null;
        switch (reason) {
            case "role-change":
                return ROLE;
            case "disabled":
                return DISABLED;
            case "password-set":
            case "password-reset-required":
            case "own-password-change":
            case "forced-password-change":
                return PASSWORD;
            case "otp-reset":
            case "own-otp-reset":
                return OTP;
            case "delete":
                return DELETED;
            case UserSessionService.REASON_CONCURRENT_LOGIN:
                return CONCURRENT;
            default:
                return null;
        }
    }

    /** 코드 → 문구. 모르는 코드(주소창에 손으로 넣은 값 포함)는 {@code null}. */
    public static String messageOf(String code) {
        return code == null ? null : MESSAGES.get(code);
    }

    /** 세션을 지우기 직전에 부른다. 모르는 코드·빈 ID 는 무시. 상한을 넘으면 만료분을 치우고, 그래도 차 있으면 기억하지 않는다. */
    public void remember(String sessionId, String code) {
        if (sessionId == null || sessionId.isEmpty() || code == null || !MESSAGES.containsKey(code)) return;
        long now = clock.getAsLong();
        if (entries.size() >= MAX_ENTRIES) {
            entries.values().removeIf(e -> e.expiresAt() <= now);
            if (entries.size() >= MAX_ENTRIES) {
                logger.warn("[Session] 끊긴 이유 보관 상한({}) — 이번 세션은 일반 만료 문구로 안내된다", MAX_ENTRIES);
                return;
            }
        }
        entries.put(sessionId, new Entry(code, now + TTL_MS));
    }

    /** 쿠키로 온 세션 ID 의 끊긴 이유 코드. 모르거나 보관 기간이 지났으면 {@code null}. */
    public String codeOf(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return null;
        Entry e = entries.get(sessionId);
        if (e == null) return null;
        if (e.expiresAt() <= clock.getAsLong()) {
            entries.remove(sessionId, e);
            return null;
        }
        return e.code();
    }

    int size() {
        return entries.size();
    }
}
