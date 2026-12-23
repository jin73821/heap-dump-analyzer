package com.heapdump.analyzer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 힙 결과 화면 Thread Overview 의 '스레드 분석 요약' 카드 머리 버튼 (2026-12-22).
 *
 * <p>'스레드 덤프로 내보내기'·'자세히 보기' 가 {@code .btn/.btn-sm/.btn-ghost/.btn-soft} 를 썼는데 이 클래스는
 * {@code core-dump.css} 에만 있고 analyze.html 은 그 파일을 싣지 않는다. 그래서 내보내기는 브라우저 기본 버튼
 * (회색 바탕·검은 2px 테두리·Arial 13.3px), 자세히 보기는 카드 제목 글자(18px 굵게)의 맨 링크로 그려졌다.
 * 오류·경고 없이 화면을 봐야만 드러나는 부류라 정적으로 막아 둔다.
 */
class HeapThreadsCardButtonTest {

    private static String res(String path) throws IOException {
        try (InputStream in = HeapThreadsCardButtonTest.class.getResourceAsStream(path)) {
            assertNotNull(in, path + " 없음");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    @DisplayName("analyze.html 은 core-dump.css 를 싣지 않으므로 그 버튼 클래스(.btn …)를 쓰지 않는다")
    void noCoreDumpButtonClassesOnAnalyzePage() throws IOException {
        String html = res("/templates/analyze.html");
        assertFalse(html.contains("/css/core-dump.css"), "전제: analyze.html 은 core-dump.css 를 싣지 않는다(실으면 이 검사를 다시 볼 것)");
        assertFalse(html.matches("(?s).*class=\"btn[ \"].*"), "정의되지 않은 .btn 클래스 — 브라우저 기본 버튼으로 그려진다");
        assertFalse(html.matches("(?s).*class=\"[^\"]*\\bbtn-(ghost|soft)\\b.*"), "core-dump.css 전용 버튼 변형");
        String js = res("/static/js/heap-threads-card.js");
        assertFalse(js.contains("'btn ") || js.contains("\"btn "), "카드 JS 도 core-dump.css 버튼 클래스를 쓰지 않는다");
    }

    @Test
    @DisplayName("카드 머리 버튼 2개는 이 화면 전용 .htc-btn — 같은 높이·글꼴, 묶음째 오른쪽")
    void headerButtonsShareOneStyle() throws IOException {
        String html = res("/templates/analyze.html");
        int card = html.indexOf("id=\"htcCard\"");
        assertTrue(card > 0, "#htcCard 가 없다");
        String head = html.substring(card, html.indexOf("id=\"htcExportMsg\"", card));
        assertTrue(head.contains("<span class=\"htc-actions\">"), "버튼 묶음(줄바꿈 때 함께 내려간다)");
        assertTrue(head.contains("class=\"htc-btn htc-export\" id=\"htcExportBtn\""), "내보내기 버튼");
        assertTrue(head.contains("class=\"htc-btn primary htc-open\""), "자세히 보기 버튼");
        assertTrue(head.contains("<span class=\"htc-btn-label\">스레드 덤프로 내보내기</span>"), "라벨은 span — 진행 중 라벨만 바꾼다");
        assertTrue(head.contains("<span class=\"htc-spin\" aria-hidden=\"true\"></span>"), "진행 표시 스피너");
        assertFalse(head.contains("&#8599;"), "글꼴마다 달리 그려지는 ↗ 문자 대신 SVG 화살표");

        assertTrue(html.contains(".htc-actions{margin-left:auto;display:flex;"), "묶음째 오른쪽");
        assertTrue(html.contains("height:28px;padding:0 12px;box-sizing:border-box;")
                && html.contains("font-family:inherit;font-size:12px;font-weight:600;"),
                "두 버튼 같은 높이·글꼴(button 은 글꼴을 상속하지 않는다)");
        assertTrue(html.contains("@media (min-width:1200px){.htc-btn{height:32px;padding:0 14px;font-size:13px}"),
                "넓은 화면 확대(카드 제목 18px)에 맞춘다");
        assertTrue(html.contains(".htc-btn[hidden],.htc-export-msg[hidden]{display:none !important}"),
                ".htc-btn 의 display 가 hidden 속성을 이기지 않게");
        assertFalse(html.contains(".htc-export:not([hidden]) + .htc-open"), "옛 여백 규칙이 남았다");
    }

    @Test
    @DisplayName("내보내는 중엔 라벨만 바꾸고(아이콘 보존) 폭을 유지한다")
    void busyStateKeepsIconAndWidth() throws IOException {
        String js = res("/static/js/heap-threads-card.js");
        assertFalse(js.contains("btn.textContent ="), "버튼 textContent 를 바꾸면 아이콘·스피너가 지워진다");
        assertTrue(js.contains("btn.querySelector('.htc-btn-label')"), "라벨 span 만 바꾼다");
        assertTrue(js.contains("btn.classList.toggle('is-busy', busy);"), "진행 표시");
        assertTrue(js.contains("btn.style.minWidth = busy ? btn.offsetWidth + 'px' : '';"),
                "라벨이 짧아져 버튼이 줄었다 늘었다 하지 않게");
        assertTrue(res("/templates/analyze.html").contains("/js/heap-threads-card.js?v=2026-12-22"), "캐시 키");
    }
}
