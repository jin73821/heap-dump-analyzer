package com.heapdump.analyzer.util;

/** 같은 이름의 파일이 이미 있어 저장하지 않았다 — 화면이 이름을 바꿔 다시 올릴 수 있게 쓸 이름을 함께 준다(409). */
public class DuplicateNameException extends IllegalArgumentException {

    private final String suggestedName;

    private final boolean preservedAnalysis;

    public DuplicateNameException(String message, String suggestedName) {
        this(message, suggestedName, false);
    }

    /** @param preservedAnalysis 파일은 없고 분석 결과만 남은 이름이다 — 이름을 바꾸거나, 그 결과를 지우고 올릴 수 있다 */
    public DuplicateNameException(String message, String suggestedName, boolean preservedAnalysis) {
        super(message);
        this.suggestedName = suggestedName;
        this.preservedAnalysis = preservedAnalysis;
    }

    public boolean preservedAnalysis() { return preservedAnalysis; }

    public String suggestedName() { return suggestedName; }
}
