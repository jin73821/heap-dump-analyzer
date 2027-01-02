package com.heapdump.analyzer.util;

import java.io.IOException;

/** 요청 본문이 상한을 넘어 읽기를 멈췄다(보안 조치 S7-002) — 응답은 413. */
public class RequestBodyTooLargeException extends IOException {

    public static final String CODE = "BODY_TOO_LARGE";
    public static final String MESSAGE = "요청 내용이 너무 큽니다.";

    public RequestBodyTooLargeException() { super(MESSAGE); }

    /** 메시지 변환기·Jackson 이 감싼 예외에서도 찾는다. */
    public static boolean causedBy(Throwable t) {
        for (int i = 0; t != null && i < 20; i++, t = t.getCause()) {
            if (t instanceof RequestBodyTooLargeException) return true;
        }
        return false;
    }
}
