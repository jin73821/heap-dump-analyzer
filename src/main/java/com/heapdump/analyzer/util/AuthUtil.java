package com.heapdump.analyzer.util;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;

public final class AuthUtil {

    private AuthUtil() {}

    /**
     * 감사 로그의 {@code by=} 값 — 파일 조작·관리 작업 로그는 반드시 수행자를 남긴다(2026-11-11).
     * {@link Authentication} 도 {@link java.security.Principal} 이라 둘 다 이 메서드 하나로 받는다.
     * 인증 정보가 없으면(필터 밖 호출·테스트) {@code unknown}.
     */
    public static String who(java.security.Principal principal) {
        if (principal == null) return "unknown";
        String n = principal.getName();
        return n == null || n.isBlank() ? "unknown" : n;
    }

    /** {@link #logSafe} 가 남기는 최대 길이 — 넘으면 자르고 {@code …} 를 붙인다. */
    static final int LOG_SAFE_MAX = 200;

    /**
     * 감사 로그에 넣는 요청 유래 문자열(대상 이름·설정값·예외 메시지)을 한 줄로 만든다 (보안 조사 S1-005).
     * CR·LF·탭 등 제어문자와 유니코드 줄 구분자(U+0085·U+2028·U+2029)를 {@code _} 로 바꿔 로그 줄 위조를 막고,
     * {@value #LOG_SAFE_MAX}자를 넘으면 자른다. null 은 SLF4J 와 같이 {@code null}.
     * <p>⚠ 비밀번호·API 키·OTP·메모·채팅 본문은 이걸 거쳐도 로그에 넣지 않는다 — 가려 주는 함수가 아니다.
     */
    public static String logSafe(Object value) {
        if (value == null) return "null";
        String s = String.valueOf(value);
        if (s.length() > LOG_SAFE_MAX) s = s.substring(0, LOG_SAFE_MAX) + "…";
        return s.replaceAll("[\\p{Cntrl}\\u0085\\u2028\\u2029]", "_");
    }

    public static boolean isAdmin(Authentication authentication) {
        if (authentication == null) return false;
        for (GrantedAuthority a : authentication.getAuthorities()) {
            if ("ROLE_ADMIN".equals(a.getAuthority())) return true;
        }
        return false;
    }
}
