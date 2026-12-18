package com.heapdump.analyzer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AI Chat 채팅 목록 첫 로딩 스피너 (2026-12-18).
 *
 * <p>목록 자리표시가 '채팅 이력이 없습니다' 였고, 첫 응답이 오기 전에 그 문구가 먼저 보였다가 목록으로 바뀌었다.
 * 자리표시를 스피너로 두고, 첫 응답 전엔 어떤 렌더도 그것을 덮지 않으며, 첫 조회 실패 시엔 스피너를 오류 문구로 바꾼다.
 * 되돌아가면 "잠깐 빈 목록이 보인다"·"스피너가 영영 돈다" 로만 나타나므로 정적으로 막아 둔다(JS 러너 없음).
 */
class AiChatSessionListLoadingTest {

    private static String res(String path) throws IOException {
        try (InputStream in = AiChatSessionListLoadingTest.class.getResourceAsStream(path)) {
            assertNotNull(in, path + " 없음");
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

    @Test
    @DisplayName("목록 자리표시는 스피너이고 '채팅 이력이 없습니다' 가 아니다")
    void placeholderIsSpinner() throws IOException {
        String html = res("/templates/ai-chat.html");
        int at = html.indexOf("<div class=\"session-list\" id=\"sessionList\">");
        assertTrue(at > 0, "#sessionList 가 없다");
        String list = html.substring(at, html.indexOf("</div>\n    </div>", at));
        assertTrue(list.contains("<span class=\"tb-spinner\" aria-hidden=\"true\"></span>"), "자리표시에 스피너가 없다");
        assertTrue(list.contains("role=\"status\""), "스피너에 role=status 가 없다");
        assertFalse(list.contains("채팅 이력이 없습니다"), "자리표시가 빈 목록 문구다 — 첫 응답 전에 잘못 보인다");
        assertTrue(html.contains("@keyframes tb-spin"), "스피너 회전 애니메이션이 없다");
    }

    @Test
    @DisplayName("첫 응답 전엔 renderSessionList 가 스피너를 덮지 않고, 첫 조회 실패 시 오류 문구로 바꾼다")
    void spinnerLifecycle() throws IOException {
        String html = res("/templates/ai-chat.html");
        assertTrue(html.contains("var _sessionsLoaded = false;"), "첫 응답 여부 플래그가 없다");

        String render = fnBody(html, "renderSessionList");
        assertTrue(render.trim().startsWith("{\n    if (!_sessionsLoaded) return;"),
                "renderSessionList 가 첫 응답 전에도 그린다(selectSession 등이 먼저 부르면 빈 목록 문구가 보인다)");

        String load = fnBody(html, "loadSessions");
        int ok = load.indexOf("_sessionsLoaded = true;");
        assertTrue(ok > 0 && ok < load.indexOf("renderSessionList();"), "성공 시 플래그를 세운 뒤 그려야 한다");
        int c = load.indexOf(".catch(");
        assertTrue(c > 0, "실패 처리가 없다");
        String onFail = load.substring(c);
        assertTrue(onFail.contains("if (_sessionsLoaded || seq !== _sessionsReq) return;") && onFail.contains("채팅 목록을 불러오지 못했습니다"),
                "첫 조회 실패 시 스피너가 영영 돈다");
        assertTrue(onFail.contains("querySelectorAll('.session-list')"),
                "배너 모바일 탭 클론까지 바꿔야 한다(함정 8)");
    }

    @Test
    @DisplayName("스피너는 나타나기 전이면 바로, 나타났으면 최소 300ms 뒤에 바뀐다 — 반쯤 나타났다 사라지는 번쩍임 방지")
    void spinnerNeverFlashes() throws IOException {
        String html = res("/templates/ai-chat.html");
        // 지연 값은 CSS animation-delay 와 같아야 '아직 안 보임' 판정이 맞다
        assertTrue(html.contains("animation: tbFadeIn .2s ease-out .15s both;"), "스피너 페이드인 지연(.15s)이 바뀌었다");
        assertTrue(html.contains("var SESSION_SPIN_DELAY_MS = 150;") && html.contains("var SESSION_SPIN_MIN_MS   = 300;"),
                "지연·최소 표시 시간 상수");

        String after = fnBody(html, "afterSessionSpinner");
        assertTrue(after.contains(".chat-layout > .session-sidebar .tb-loading-wrap"),
                "화면에 보이는 원본 목록의 스피너로 재야 한다(배너 클론은 숨어 있어 애니메이션이 돌지 않는다)");
        assertTrue(after.contains("x.animationName === 'tbFadeIn'") && after.contains("document.timeline.currentTime")
                && after.contains("now - a.startTime"), "페이드인 시작부터 흐른 시간으로 판정해야 한다(currentTime 은 끝나면 멈춘다)");
        assertTrue(after.contains("elapsed < SESSION_SPIN_DELAY_MS ? 0 : SESSION_SPIN_DELAY_MS + SESSION_SPIN_MIN_MS - elapsed"),
                "나타나기 전이면 바로, 나타났으면 최소 표시 시간을 채운다");
        assertTrue(after.contains("if (!a || a.startTime == null || now == null) { done(); return; }"),
                "애니메이션이 없으면(동작 줄이기·미지원) 기다리지 않는다");

        String load = fnBody(html, "loadSessions");
        assertTrue(load.contains("if (_sessionsLoaded) show(); else afterSessionSpinner(show);"),
                "첫 응답만 스피너 최소 표시를 거친다 — 다시 읽을 땐 바로 그린다");
        assertTrue(load.contains("var seq = ++_sessionsReq;") && load.contains("if (seq !== _sessionsReq) return;"),
                "늦게 온 옛 응답(기다리는 사이 필터를 바꾼 경우)이 새 목록을 덮는다");
    }

    @Test
    @DisplayName("처음 열 때 목록 API 는 한 번만 — 같은 URL 동시 요청은 캐시 잠금으로 두 번째가 첫 응답을 기다린다")
    void singleInitialFetch() throws IOException {
        String html = res("/templates/ai-chat.html");
        String init = fnBody(html, "init");
        assertTrue(init.contains("loadSessions(fillFilenameFilter);"), "첫 목록 결과로 파일 필터를 채워야 한다");
        assertFalse(html.contains("loadFilenameFilter"), "필터용 목록 조회가 따로 남아 있다");
        assertFalse(fnBody(html, "fillFilenameFilter").contains("fetch("), "필터 채우기는 받은 목록만 쓴다");
        // 다른 호출부는 인자 없이 — setTimeout·이벤트가 넘기는 값이 onFirstLoad 로 들어가면 안 된다
        assertTrue(html.contains("setTimeout(function() { loadSessions(); }, 300)"), "검색 디바운스가 loadSessions 를 직접 넘긴다");
        assertFalse(html.contains("setTimeout(loadSessions"), "검색 디바운스가 loadSessions 를 직접 넘긴다");
    }
}
