package com.heapdump.analyzer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AI 이용 시 중요정보 입력 금지 안내 (2026-12-08).
 *
 * <p>사내 점검 요구: AI Chat 화면과 분석 결과 플로팅 AI 채팅에서 개인신용정보 등 중요정보를 입력하지 않도록 이용자에게 알린다.
 * 채팅을 열 때(대화를 불러올 때·새 대화) 맨 아래에 안내가 붙고, 마지막 기록이 오늘과 다른 날이면 그 앞에 오늘 날짜 구분선을 긋는다.
 * 빠지면 예외 없이 "안내가 안 보이는" 것으로만 나타나므로 정적으로 막아 둔다(JS 러너 없음 — 동작은 헤드리스로 실측).
 */
class AiUsageNoticeTest {

    private static final String NOTICE_PHRASE = "중요정보는 입력하지 마세요";

    private static String res(String path) throws IOException {
        try (InputStream in = AiUsageNoticeTest.class.getResourceAsStream(path)) {
            assertNotNull(in, path + " 없음");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** {@code function name(} 의 본문(중괄호 짝까지). 문자열 속 중괄호는 이 함수들에 없다. */
    private static String fnBody(String src, String name) {
        Matcher m = Pattern.compile("function " + Pattern.quote(name) + "\\s*\\(").matcher(src);
        assertTrue(m.find(), "function " + name + " 이 있어야 한다");
        int open = src.indexOf('{', m.end());
        int depth = 0;
        for (int i = open; i < src.length(); i++) {
            char c = src.charAt(i);
            if (c == '{') depth++;
            else if (c == '}' && --depth == 0) return src.substring(open, i + 1);
        }
        throw new AssertionError(name + " 본문이 닫히지 않는다");
    }

    private static int count(String s, String needle) {
        int n = 0;
        for (int i = s.indexOf(needle); i >= 0; i = s.indexOf(needle, i + 1)) n++;
        return n;
    }

    @Test
    @DisplayName("안내 문구는 llm-guard.js 한 곳에만 있고 두 화면은 LlmGuard.usageNotice 로 그린다")
    void noticeTextSingleSource() throws IOException {
        String guard = res("/static/js/llm-guard.js");
        assertEquals(1, count(guard, NOTICE_PHRASE), "문구는 llm-guard.js 에 한 번");
        assertTrue(guard.contains("usageNotice: usageNotice") && guard.contains("isOtherDay: isOtherDay")
                && guard.contains("todayLabel: todayLabel") && guard.contains("dayKey: dayKey"), "window.LlmGuard 로 내보내야 한다");
        assertTrue(guard.contains("textContent = NOTICE_TITLE") && guard.contains("textContent = NOTICE_BODY"),
                "문구는 textContent 로 넣는다");

        assertFalse(res("/templates/ai-chat.html").contains(NOTICE_PHRASE), "AI Chat 화면에 문구를 따로 두지 않는다");
        assertFalse(res("/static/js/analyze.js").contains(NOTICE_PHRASE), "플로팅 채팅에 문구를 따로 두지 않는다");
    }

    @Test
    @DisplayName("AI Chat — 빈 대화·기록 있는 대화 모두 열 때 안내, 다른 날이면 오늘 날짜 구분선을 먼저")
    void aiChatPageShowsNoticeOnOpen() throws IOException {
        String page = res("/templates/ai-chat.html");
        String load = fnBody(page, "loadMessages");
        assertTrue(load.contains("appendUsageNotice(null)"), "빈 대화: 환영 문구 뒤에 안내");
        assertTrue(load.contains("appendUsageNotice(messages[messages.length - 1].createdAt)"), "기록 있는 대화: 마지막 기록 시각으로 판정");
        assertTrue(load.indexOf("messages.forEach") < load.indexOf("appendUsageNotice(messages["), "안내는 기록 뒤(맨 아래)");

        String notice = fnBody(page, "appendUsageNotice");
        assertTrue(notice.contains("LlmGuard.isOtherDay(lastAt)") && notice.contains("appendDateSep(LlmGuard.todayLabel()"),
                "다른 날이면 오늘 날짜 구분선");
        assertTrue(notice.indexOf("appendDateSep(") < notice.indexOf("LlmGuard.usageNotice()"), "구분선이 안내보다 앞");
        assertFalse(notice.contains("_messages"), "안내는 LLM 에 보내는 대화에 넣지 않는다");
    }

    @Test
    @DisplayName("AI Chat — 보낼 때 날짜 구분선은 표시 글자가 아니라 날짜 키로 비교한다(안내 앞 구분선과 '오늘' 이중 방지)")
    void aiChatSendComparesDayKey() throws IOException {
        String page = res("/templates/ai-chat.html");
        String send = fnBody(page, "_send");
        assertTrue(send.contains("getAttribute('data-day')"), "마지막 구분선의 data-day 와 비교");
        assertFalse(send.contains(".textContent : ''"), "표시 글자 비교로 되돌리면 안내 뒤 첫 전송에 구분선이 하나 더 생긴다");
        assertTrue(fnBody(page, "appendDateSep").contains("setAttribute('data-day'"), "모든 구분선에 data-day");
        assertTrue(fnBody(page, "loadMessages").contains("appendDateSep(dateStr, dayKeyOf(m.createdAt))"), "기록 구분선에도 날짜 키");
    }

    @Test
    @DisplayName("플로팅 채팅 — 새 대화·이전 대화 복원 모두 안내, 다른 날이면 오늘 날짜 구분선(양옆 선)")
    void floatingChatShowsNoticeOnOpen() throws IOException {
        String js = res("/static/js/analyze.js");
        assertTrue(fnBody(js, "showChatWelcome").contains("appendChatUsageNotice(null)"), "환영 문구 뒤에 안내");
        String load = fnBody(js, "loadChatMessages");
        assertTrue(load.contains("appendChatUsageNotice(messages[messages.length - 1].createdAt)"), "복원한 대화: 마지막 기록 시각으로 판정");
        assertTrue(load.indexOf("appendContextResetNotice()") < load.indexOf("appendChatUsageNotice(messages["),
                "'여기까지 이전 대화' 줄 다음에 안내");

        String notice = fnBody(js, "appendChatUsageNotice");
        assertTrue(notice.contains("LlmGuard.isOtherDay(lastAt)") && notice.contains("appendChatDateSep(LlmGuard.todayLabel())"),
                "다른 날이면 오늘 날짜 구분선");
        assertFalse(notice.contains("_aiChatMessages"), "안내는 LLM 에 보내는 대화에 넣지 않는다");

        assertTrue(fnBody(js, "appendChatDateSep").contains("'ai-chat-date-sep'"), "구분선은 클래스로 그린다");
        String css = res("/static/css/analyze.css");
        assertTrue(css.contains(".ai-chat-date-sep::before, .ai-chat-date-sep::after"), "양옆 1px 선");
    }

    @Test
    @DisplayName("안내 모양 — 좌측 색 띠·그림자 없이, 두 화면이 모두 싣는 llm-guard.css 에")
    void noticeStyle() throws IOException {
        String css = res("/static/css/llm-guard.css");
        Matcher m = Pattern.compile("\\.lgu-notice \\{([^}]*)\\}").matcher(css);
        assertTrue(m.find(), ".lgu-notice 규칙이 있어야 한다");
        String rule = m.group(1);
        assertFalse(rule.contains("border-left"), "좌측 색 띠 금지");
        assertFalse(rule.contains("box-shadow"), "그림자 카드 금지");
        assertTrue(rule.contains("align-self: center"), "세로 flex 대화 칸에서 가운데");

        for (String page : new String[] {"/templates/ai-chat.html", "/templates/analyze.html"}) {
            String html = res(page);
            assertTrue(html.contains("/css/llm-guard.css?v=") && html.contains("/js/llm-guard.js?v="), page + " 가 모듈을 실어야 한다");
        }
    }
}
