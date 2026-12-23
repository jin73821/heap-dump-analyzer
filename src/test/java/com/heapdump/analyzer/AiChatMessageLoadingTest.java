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
 * AI Chat 대화 내용 로딩 스피너 + 페이드인/아웃 (2026-12-22).
 *
 * <p>채팅을 누르면 응답이 올 때까지 앞 채팅의 내용이 그대로 보였다가 바뀌었다. 지금은 지금 내용이 흐려지며 사라지고,
 * 150ms 안에 응답이 없으면 스피너가 페이드인, 응답이 오면 스피너 페이드아웃 + 새 내용 페이드인이다.
 * 되돌아가면 "스피너가 영영 돈다"·"늦게 온 옛 응답이 새 채팅을 덮는다"·"앞 채팅 맥락으로 질문이 나간다" 로만 나타나므로
 * 정적으로 막아 둔다(JS 러너 없음 — 동작은 헤드리스 Chrome 으로 실측했다).
 */
class AiChatMessageLoadingTest {

    private static String page() throws IOException {
        try (InputStream in = AiChatMessageLoadingTest.class.getResourceAsStream("/templates/ai-chat.html")) {
            assertNotNull(in, "ai-chat.html 없음");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** {@code function name(} 의 본문(중괄호 짝까지). */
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
    @DisplayName("스피너 마크업·페이드 CSS — 대화 영역 위에 겹치고, 켜고 끄는 건 opacity 전환이다")
    void markupAndFadeCss() throws IOException {
        String html = page();
        int at = html.indexOf("<div class=\"chat-msg-loading\" id=\"chatLoading\">");
        assertTrue(at > html.indexOf("id=\"chatMessages\""), "#chatLoading 은 #chatMessages 다음(같은 .chat-area 안)에 있어야 한다");
        String box = html.substring(at, html.indexOf("</div>", at));
        assertTrue(box.contains("role=\"status\"") && box.contains("<span class=\"tb-spinner\" aria-hidden=\"true\"></span>"),
                "스피너(목록 스피너와 같은 .tb-spinner)·role=status");

        assertTrue(html.contains(".chat-area { flex: 1; display: flex; flex-direction: column; background: #FAFBFC; position: relative; }"),
                "스피너의 위치 기준은 .chat-area 다");
        assertTrue(html.contains("transition: opacity .2s ease-out;\n        }"), "#chatMessages 페이드인(0.2초)");
        assertTrue(html.contains(".chat-messages.is-loading { opacity: 0; pointer-events: none; transition-duration: .15s; }"),
                "누르면 지금 내용이 페이드아웃(0.15초)");
        assertTrue(html.contains("transition: opacity .2s ease-out, visibility 0s linear .2s;"),
                "스피너를 끌 때 visibility 를 늦게 내려 페이드아웃이 끝까지 보여야 한다");
        assertTrue(html.contains(".chat-msg-loading.is-visible { opacity: 1; visibility: visible; transition: opacity .2s ease-out, visibility 0s; }"),
                "스피너 페이드인");
        assertTrue(html.contains(".chat-messages, .chat-msg-loading, .chat-msg-loading.is-visible { transition: none; }"),
                "동작 줄이기에선 페이드를 끈다");
    }

    @Test
    @DisplayName("스피너는 150ms 뒤에야 나타나고, 나타났으면 최소 300ms 머문 뒤 새 내용으로 바뀐다")
    void delayedSpinnerWithMinimum() throws IOException {
        String html = page();
        assertTrue(html.contains("var MSG_SPIN_DELAY_MS = 150;") && html.contains("var MSG_SPIN_MIN_MS   = 300;"),
                "지연·최소 표시 시간(목록 스피너·메모장 이력 창과 같은 값)");

        String start = fnBody(html, "startChatLoading");
        assertTrue(start.contains("msgs.classList.add('is-loading');"), "누르는 즉시 지금 내용 페이드아웃");
        assertTrue(start.contains("if (_msgSpinShownAt) return;"), "이미 보이는 스피너는 연달아 눌러도 다시 숨기지 않는다");
        assertTrue(start.contains("}, MSG_SPIN_DELAY_MS);") && start.contains("ov.classList.add('is-visible');"),
                "스피너는 지연 뒤에 켠다");
        assertTrue(start.contains("ov.style.top = msgs.offsetTop + 'px';") && start.contains("ov.style.height = msgs.offsetHeight + 'px';"),
                "스피너는 입력칸을 뺀 대화 영역 가운데");

        String finish = fnBody(html, "finishChatLoading");
        assertTrue(finish.contains("var wait = _msgSpinShownAt ? _msgSpinShownAt + MSG_SPIN_MIN_MS - Date.now() : 0;"),
                "안 보였으면 바로, 보였으면 최소 표시 시간을 채운다");
        assertTrue(finish.contains("if (seq !== _msgReq) return;"), "기다리는 사이 다른 채팅을 눌렀으면 그리지 않는다");
        int off = finish.indexOf("classList.remove('is-visible')");
        int fresh = finish.indexOf("msgs.style.transition = 'none';");
        int render = finish.indexOf("render();");
        assertTrue(off > 0 && off < render, "스피너 페이드아웃은 새 내용과 함께 시작한다");
        assertTrue(fresh > 0 && fresh < render, "새 내용은 투명에서 시작해 페이드인한다(반쯤 흐려진 옛 내용에서 바뀌지 않게)");
        assertTrue(finish.contains("} finally {") && finish.indexOf("msgs.classList.remove('is-loading');") > finish.indexOf("} finally {"),
                "그리다 실패해도 내용이 투명한 채로 남지 않는다");

        // 켜고 끄는 곳은 세 함수뿐
        assertEquals(1, count(html, "classList.add('is-visible')"), "스피너를 켜는 곳은 startChatLoading 하나");
        assertEquals(2, count(html, "getElementById('chatLoading').classList.remove('is-visible')"),
                "스피너를 끄는 곳은 finishChatLoading·cancelChatLoading 둘");
    }

    @Test
    @DisplayName("loadMessages — 요청 순번으로 옛 응답을 버리고, 실패하면 스피너를 내리고 '다시 시도' 를 둔다")
    void loadMessagesLifecycle() throws IOException {
        String html = page();
        String load = fnBody(html, "loadMessages");
        assertTrue(load.contains("var seq = ++_msgReq;") && load.indexOf("startChatLoading();") > load.indexOf("var seq = ++_msgReq;"),
                "요청마다 순번을 올리고 로딩을 시작한다");
        assertTrue(load.contains(".then(checkAuth)"), "세션 만료(로그인 화면 HTML)를 JSON 파싱 오류로 삼키지 않는다");
        assertTrue(load.contains("if (!Array.isArray(messages))") && load.contains("bad.userMessage = messages && messages.error;"),
                "404 등 오류 본문을 배열로 읽지 않고 서버 문구를 보인다");
        assertTrue(load.indexOf("if (seq !== _msgReq) return;") < load.indexOf("finishChatLoading(seq, function() {"),
                "늦게 온 옛 응답은 그리지 않는다");
        assertTrue(load.indexOf("_msgLoadedId = sessionId;") > load.indexOf("container.scrollTop = container.scrollHeight;"),
                "다 그린 뒤에야 보낼 수 있다");

        int c = load.indexOf(".catch(function(e) {");
        assertTrue(c > 0, "실패 처리가 없다 — 스피너가 영영 돈다");
        String onFail = load.substring(c);
        assertTrue(onFail.contains("finishChatLoading(seq,") && onFail.contains("대화 내용을 불러오지 못했습니다.")
                && onFail.contains("retry.textContent = '다시 시도';") && onFail.contains("loadMessages(sessionId);"),
                "실패하면 스피너를 내리고 다시 시도를 둔다");
        assertTrue(onFail.contains("_messages = [];"), "실패한 채팅에서 앞 채팅의 기록이 남지 않게");
        assertTrue(onFail.contains("createTextNode(detail)") && !onFail.contains("innerHTML = '<"),
                "서버·오류 문구는 텍스트로만 넣는다");
    }

    @Test
    @DisplayName("불러오는 중·실패한 채팅에선 보내지 않고, 같은 채팅을 다시 눌러도 다시 읽지 않으며, 보던 채팅을 지우면 로딩을 버린다")
    void sendAndReselectGuards() throws IOException {
        String html = page();
        assertTrue(fnBody(html, "sendMessage").contains("if (_msgLoadedId !== _activeSessionId) return;"),
                "불러오기 전에 보내면 앞 채팅의 _messages 가 맥락으로 나간다");

        String select = fnBody(html, "selectSession");
        assertTrue(select.contains("var reload = !(id === _activeSessionId && (_msgLoadedId === id || _msgPendingId === id));")
                && select.contains("if (reload) loadMessages(id);"),
                "열려 있거나 불러오는 중인 채팅을 다시 누르면 다시 읽지 않는다(페이드 깜빡임·스트리밍 말풍선 지워짐)");
        assertFalse(select.contains("\n    loadMessages(id);"), "조건 없이 다시 읽는다");

        assertTrue(fnBody(html, "deleteSession").contains("cancelChatLoading();"), "보던 채팅을 지우면 스피너를 내리고 응답을 버린다");
        String cancel = fnBody(html, "cancelChatLoading");
        assertTrue(cancel.contains("_msgReq++;") && cancel.contains("_msgPendingId = null;") && cancel.contains("msgs.classList.remove('is-loading');"),
                "취소는 순번을 올리고 상태·페이드를 되돌린다");
    }
}
