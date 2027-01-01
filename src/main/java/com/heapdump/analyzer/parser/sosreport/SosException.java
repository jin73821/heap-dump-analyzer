package com.heapdump.analyzer.parser.sosreport;

/** 분석을 끝내는 사유(시간 초과·취소·형식 아님·상한 초과). {@code code} 는 화면·DB 의 실패 코드다. */
public class SosException extends RuntimeException implements com.heapdump.analyzer.util.UserFacing {
    private final String code;

    public SosException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() { return code; }
}
