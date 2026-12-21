package com.heapdump.analyzer.util;

/**
 * 저장된 시크릿(API 키·토큰·비밀번호)을 설정 화면에 "무엇이 저장돼 있는지" 알아볼 만큼만 보여 주는 마스킹 (보안 조사 S5-006).
 *
 * <p>규칙은 하나다 — <b>앞쪽은 한 글자도 보여 주지 않고, 뒤쪽은 많아야 {@value #TAIL}자</b>.
 * 그것도 값이 {@value #MIN_LENGTH_FOR_TAIL}자 이상일 때만 보여 준다(가려진 부분이 최소 12자는 남는다).
 * 예전 규칙(앞 4 + 뒤 4, LLM 키는 앞 7 + 뒤 4)은 8자짜리 값이면 앞뒤를 합쳐 <b>전체</b>를 돌려줬다.
 * 비밀번호는 꼬리도 주지 않는다({@link #password}).
 *
 * <p>마스킹 문자열은 ADMIN 응답에만 싣는다 — USER 가 보는 설정 조회 API 는 설정 여부·정상 여부만 준다.
 */
public final class SecretMask {

    private SecretMask() {}

    /** 값을 아예 드러내지 않을 때의 표기. */
    public static final String HIDDEN = "****";

    /** 복호화 결과가 손상된 시크릿 표기 — 정상처럼 가리면 사용자가 문제를 알아채지 못한다. */
    public static final String CORRUPTED = "손상됨";

    /** 보여 주는 꼬리 글자 수 상한. */
    public static final int TAIL = 4;

    /** 꼬리를 보여 주는 최소 길이 — 이보다 짧으면 {@link #HIDDEN} 만. */
    public static final int MIN_LENGTH_FOR_TAIL = 16;

    /** API 키·토큰: 빈 값은 "", 짧으면 {@code ****}, 길면 {@code ****} + 뒤 {@value #TAIL}자. */
    public static String key(String value) {
        if (value == null || value.isEmpty()) return "";
        if (value.length() < MIN_LENGTH_FOR_TAIL) return HIDDEN;
        return HIDDEN + value.substring(value.length() - TAIL);
    }

    /** 비밀번호: 빈 값은 "", 나머지는 길이와 무관하게 {@code ****}. */
    public static String password(String value) {
        if (value == null || value.isEmpty()) return "";
        return HIDDEN;
    }
}
