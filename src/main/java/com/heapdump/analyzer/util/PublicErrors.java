package com.heapdump.analyzer.util;

import org.slf4j.Logger;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.UUID;

/**
 * 예외를 응답 문구로 바꾸는 한 곳 (보안 조치 S6-006).
 *
 * <p>{@code IOException} 의 문구에는 절대경로가, DB 예외에는 SQL·테이블·컬럼 이름이, 연결 예외에는 내부 주소가 들어 있다.
 * 그래서 우리가 사용자용으로 쓴 문구만 그대로 내보내고, 나머지는 고정 문구 + 오류 번호로 바꾼 뒤 원문은 같은 번호로 로그에 남긴다.
 * 넓은 {@code catch (Exception|IOException|RuntimeException|Throwable)} 에서 {@code getMessage()} 를 응답에 직접 싣지 말 것 —
 * {@code ExceptionMessageLeakGuardTest} 가 막는다.
 */
public final class PublicErrors {

    private static final String APP_PACKAGE = "com.heapdump.";

    private PublicErrors() {}

    /** 사용자용 문구면 {@code what: 문구}, 아니면 {@code what (오류 번호 …)}. */
    public static String text(Logger log, String what, Throwable e) {
        return isUserFacing(e) ? what + ": " + e.getMessage() : withRef(log, what, e);
    }

    /** 사용자용 문구면 그 문구만, 아니면 {@code fallback (오류 번호 …)}. */
    public static String only(Logger log, String fallback, Throwable e) {
        return isUserFacing(e) ? e.getMessage() : withRef(log, fallback, e);
    }

    /**
     * LLM·RAG 처럼 <b>외부 연결</b>이 실패했을 때 — 설정을 고칠 수 있는 ADMIN 에게는 원인을, 그 밖에는 오류 번호만 준다.
     * 호출자는 {@link SecurityContextHolder} 로 본다(별도 스레드면 {@code DelegatingSecurityContextRunnable} 필요 — 없으면 번호만 나간다).
     */
    public static String forViewer(Logger log, String what, Throwable e) {
        if (!viewerIsAdmin()) return text(log, what, e);
        String m = e.getMessage();
        return what + ": " + (m == null || m.isBlank() ? e.getClass().getSimpleName() : m);
    }

    public static boolean viewerIsAdmin() {
        return AuthUtil.isAdmin(SecurityContextHolder.getContext().getAuthentication());
    }

    /**
     * 우리가 사용자에게 보이려고 쓴 문구인가 — {@link UserFacing}, 또는 앱 코드가 직접 던진
     * {@code IllegalArgumentException}·{@code IllegalStateException}(입력 검증 관례). 같은 형식이라도 JDK·라이브러리가 던진 것
     * ({@code NumberFormatException}, {@code Enum.valueOf} 등)은 스택의 첫 줄이 앱 패키지가 아니라서 걸러진다.
     */
    public static boolean isUserFacing(Throwable e) {
        if (e == null || e.getMessage() == null || e.getMessage().isBlank()) return false;
        if (e instanceof UserFacing) return true;
        if (!(e instanceof IllegalArgumentException) && !(e instanceof IllegalStateException)) return false;
        StackTraceElement[] st = e.getStackTrace();
        return st.length > 0 && st[0].getClassName().startsWith(APP_PACKAGE);
    }

    /** 저장 공간 부족 — 사용자가 원인을 알아야 기다리거나 정리를 부탁할 수 있다. 문구는 우리 것으로 바꾼다(원문에는 경로가 붙기도 한다). */
    private static boolean isDiskFull(Throwable e) {
        String m = e.getMessage();
        return e instanceof java.io.IOException && m != null
                && (m.contains("No space left on device") || m.contains("Disk quota exceeded"));
    }

    private static String withRef(Logger log, String what, Throwable e) {
        String ref = UUID.randomUUID().toString().substring(0, 8);
        log.warn("[Error] ref={} — {}", ref, what, e);
        return what + (isDiskFull(e) ? ": 서버 디스크 공간이 부족합니다" : "") + " (오류 번호 " + ref + ")";
    }
}
