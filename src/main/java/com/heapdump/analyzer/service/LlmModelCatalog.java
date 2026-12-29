package com.heapdump.analyzer.service;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 프로바이더별 선택 가능 모델과 모델 세대별 요청 규칙 (2026-12-25, LLM_RAG.md 함정 148).
 *
 * <p>화면({@code llm-settings.html} 의 {@code _providerModels})과 순서까지 같아야 한다 — {@code LlmModelCatalogTest} 가 검사한다.
 * 종료됐거나 종료 예고된 모델은 넣지 않는다. 목록에 없는 모델은 화면의 '직접 입력' 으로 쓴다.
 */
public final class LlmModelCatalog {

    private LlmModelCatalog() {}

    /** Anthropic Messages API — 지원 중(Active)이고 누구나 쓸 수 있는 모델. */
    public static final List<String> CLAUDE_MODELS = Collections.unmodifiableList(Arrays.asList(
        "claude-opus-5-6", "claude-sonnet-5-6", "claude-haiku-5-5", "claude-fable-5-2",
        "claude-opus-5-5", "claude-opus-5", "claude-opus-4-8", "claude-opus-4-7", "claude-opus-4-6",
        "claude-sonnet-5-5", "claude-sonnet-5", "claude-sonnet-4-6",
        "claude-haiku-4-5",
        "claude-fable-5-1", "claude-fable-5"
    ));

    /** OpenAI Chat Completions 로 부를 수 있는 모델. {@code -pro} 는 Responses API 전용이라 넣지 않는다. */
    public static final List<String> GPT_MODELS = Collections.unmodifiableList(Arrays.asList(
        "gpt-6.3-astra", "gpt-6.2-sol", "gpt-6.1-terra", "gpt-6-luna",
        "gpt-6.2-astra", "gpt-6-astra", "gpt-6.1-sol", "gpt-6-sol",
        "gpt-5.6-sol", "gpt-5.6-terra", "gpt-5.6-luna",
        "gpt-5.5", "gpt-5.4", "gpt-5.4-mini", "gpt-5.2"
    ));

    /** Genspark 도움말의 제공 모델 중 원 제공사 ID 를 그대로 쓰는 Claude·GPT 계열. */
    public static final List<String> GENSPARK_MODELS = Collections.unmodifiableList(Arrays.asList(
        "claude-opus-5-6", "claude-sonnet-5-6", "claude-haiku-5-5", "claude-fable-5-2",
        "gpt-6.3-astra", "gpt-6.2-sol", "gpt-6.1-terra", "gpt-6-luna",
        "claude-opus-5-5", "claude-opus-5", "claude-opus-4-8", "claude-opus-4-7",
        "claude-sonnet-5-5", "claude-sonnet-5",
        "claude-fable-5-1", "claude-fable-5",
        "gpt-6.2-astra", "gpt-6-astra", "gpt-6.1-sol", "gpt-6-sol",
        "gpt-5.6-sol", "gpt-5.6-terra", "gpt-5.6-luna"
    ));

    /** 답변 전에 추론 토큰을 쓰는 모델 — 출력 상한이 작으면 본문 없이 끝난다. */
    private static final Pattern REASONING = Pattern.compile(
        "^(?:gpt-(?:[5-9]|\\d{2})|o[1-9]|claude-(?:opus|sonnet|haiku|fable|mythos)-[5-9])(?:\\D.*)?$");

    /** 설정 API 의 {@code providerModels}. custom 은 게이트웨이마다 달라 빈 목록이다. */
    public static Map<String, List<String>> byProvider() {
        Map<String, List<String>> m = new LinkedHashMap<>();
        m.put("claude", CLAUDE_MODELS);
        m.put("gpt", GPT_MODELS);
        m.put("genspark", GENSPARK_MODELS);
        m.put("custom", Collections.emptyList());
        return m;
    }

    public static boolean isReasoningModel(String model) {
        return model != null && REASONING.matcher(model.trim()).matches();
    }

    /** 추론 토큰도 출력 상한에 포함되므로 추론 모델은 최소 8,000 을 준다. */
    public static int effectiveMaxOutputTokens(String model, int configured) {
        return Math.max(configured, isReasoningModel(model) ? 8000 : 2000);
    }

    /**
     * 출력 상한 필드 이름. OpenAI 추론 모델은 {@code max_tokens} 를 400 으로 거부한다.
     * Genspark·사내 게이트웨이는 {@code max_completion_tokens} 를 모를 수 있어 종전 이름을 유지한다.
     */
    public static String maxTokensField(String provider) {
        return "gpt".equals(provider) ? "max_completion_tokens" : "max_tokens";
    }
}
