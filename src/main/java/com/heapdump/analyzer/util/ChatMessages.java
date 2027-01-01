package com.heapdump.analyzer.util;

import com.heapdump.analyzer.model.entity.AiChatMessage;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * 채팅 요청의 {@code messages} 검사와 세션 이력 조립 (보안 조치 S8-006).
 *
 * <p>입력 점검({@code LlmGuardService.checkInput}·{@code PromptSecurityService.screenChatInput})은 마지막 user 메시지만 본다.
 * 그래서 {@code system} 역할이나 지어낸 앞선 이력이 그대로 LLM 으로 가면 점검을 우회한다.
 * 역할은 {@code user}·{@code assistant} 만, 마지막은 {@code user} 만 받고, 세션 채팅의 앞 이력은 {@link #history} 로 DB 에서 읽는다.
 */
public final class ChatMessages {

    public static final int MAX_MESSAGES = 200;
    public static final String CODE_EMPTY = "EMPTY_MESSAGES";
    public static final String CODE_INVALID = "INVALID_MESSAGES";

    private ChatMessages() {}

    /** 검사 결과 — {@code code} 가 null 이면 통과. */
    public record Parsed(List<Map<String, String>> messages, String code, String error) {
        public boolean ok() { return code == null; }
        public Map<String, String> last() { return messages.get(messages.size() - 1); }
    }

    public static boolean isAllowedRole(Object role) {
        return "user".equals(role) || "assistant".equals(role);
    }

    public static Parsed parse(Object raw) {
        if (raw == null || raw instanceof List<?> l && l.isEmpty()) return new Parsed(null, CODE_EMPTY, "메시지가 비어있습니다.");
        if (!(raw instanceof List<?> list)) return invalid();
        if (list.size() > MAX_MESSAGES) return new Parsed(null, CODE_INVALID, "대화가 너무 깁니다. 새 대화를 시작하세요.");
        List<Map<String, String>> out = new ArrayList<>(list.size());
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m) || !isAllowedRole(m.get("role")) || !(m.get("content") instanceof String content)) {
                return invalid();
            }
            out.add(message((String) m.get("role"), content));
        }
        if (!"user".equals(out.get(out.size() - 1).get("role"))) return invalid();
        return new Parsed(out, null, null);
    }

    private static Parsed invalid() {
        return new Parsed(null, CODE_INVALID, "메시지 형식이 올바르지 않습니다.");
    }

    /**
     * 저장된 대화에서 최근 {@code want} 개를 LLM 이력으로 고른다. 답을 받지 못한 user 메시지(오류·중단)는 뺀다 — 화면도 그 턴을 이력에서 지운다.
     * {@code want} 는 화면이 들고 있는 이력 수다 — '이전 대화 포함' 을 끈 화면은 0 을 보내므로 그 설정이 지켜진다.
     */
    public static List<Map<String, String>> history(List<AiChatMessage> saved, int want, UnaryOperator<String> maskAssistant) {
        LinkedList<Map<String, String>> out = new LinkedList<>();
        if (saved == null || want <= 0) return out;
        for (int i = saved.size() - 1; i > 0 && out.size() + 2 <= want; i--) {
            AiChatMessage a = saved.get(i), u = saved.get(i - 1);
            if (!"assistant".equals(a.getRole()) || !"user".equals(u.getRole())) continue;
            out.addFirst(message("assistant", maskAssistant.apply(a.getContent())));
            out.addFirst(message("user", u.getContent()));
            i--;
        }
        return out;
    }

    private static Map<String, String> message(String role, String content) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("role", role);
        m.put("content", content == null ? "" : content);
        return m;
    }
}
