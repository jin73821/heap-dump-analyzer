package com.heapdump.analyzer.service;

/** 본인 확인용 현재 비밀번호가 틀림 — {@link CurrentPasswordGuard} 가 이 실패만 센다(정책 위반·빈 값과 구분). */
public class CurrentPasswordMismatchException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    public CurrentPasswordMismatchException(String message) {
        super(message);
    }
}
