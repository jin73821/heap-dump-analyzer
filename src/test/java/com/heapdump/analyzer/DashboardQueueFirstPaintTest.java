package com.heapdump.analyzer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 대시보드 Analysis Queue 첫 화면 · 안내/경고 아이콘 (2026-12-05 제보).
 *
 * <p>① 큐 패널을 숨겨 두었다가 {@code /api/queue/status} 응답 뒤에 띄워서 새로고침마다 깜빡였다
 * (빈 자리 → 패널, 보라 점 → 초록, Refresh 버튼 회전). 이제 서버가 같은 상태를 먼저 그린다.
 * ② dashboard-intro·disk-warn-banner 아이콘이 i·! 의 점을 길이 0.01 선으로 그리면서 stroke-linecap 이 없어
 * 점이 거의 보이지 않았다. 둘 다 화면으로만 드러나는 부류라 고정점을 박아 둔다.
 */
class DashboardQueueFirstPaintTest {

    private static String page(boolean idle, String current, int waiting) {
        Map<String, Object> m = DashboardDetectSummaryTest.dashboardModel();
        m.put("queueIdle", idle);
        m.put("queueCurrent", current);
        m.put("queueWaiting", waiting);
        m.put("diskUsedPercent", 93);
        return DashboardDetectSummaryTest.render("index", m);
    }

    private static String panel(String html) {
        int a = html.indexOf("id=\"queuePanel\"");
        int b = html.indexOf("id=\"queueUpdated\"", a);
        assertTrue(a > 0 && b > a, "큐 패널을 찾지 못함");
        return html.substring(html.lastIndexOf('<', a), b);
    }

    @Test
    @DisplayName("대기 작업이 없으면 첫 화면부터 패널·초록 점·안내 문구가 보인다")
    void idleIsServerRendered() {
        String p = panel(page(true, null, 0));
        assertTrue(p.contains("class=\"queue-panel visible\""), p);
        assertTrue(p.contains("class=\"queue-dot idle\""), p);
        assertTrue(p.contains("data-state=\"idle\""), p);
        assertTrue(p.contains("대기 중인 분석 작업이 없습니다"), p);
        assertFalse(p.contains("ANALYZING"), p);
    }

    @Test
    @DisplayName("분석 중·대기가 있으면 같은 행을 서버가 그린다 — 파일명은 이스케이프·경로 인코딩")
    void busyIsServerRendered() {
        String p = panel(page(false, "a<b> c.hprof", 2));
        assertTrue(p.contains("class=\"queue-dot\""), "busy 인데 idle 점: " + p);
        assertTrue(p.contains("data-state=\"busy\""), p);
        assertTrue(p.contains("ANALYZING"), p);
        assertTrue(p.contains("a&lt;b&gt; c.hprof"), "파일명이 이스케이프되지 않음: " + p);
        assertTrue(p.contains("href=\"/analyze/a%3Cb%3E%20c.hprof\""), p);
        assertTrue(p.contains("id=\"queueElapsedChip\""), p);
        assertTrue(p.contains("2개 대기 중"), p);
        assertFalse(p.contains("대기 중인 분석 작업이 없습니다"), p);
    }

    @Test
    @DisplayName("스크립트는 서버가 그린 idle 을 다시 그리지 않고, 첫 조회에서 버튼을 돌리지 않는다")
    void scriptKeepsServerPaint() throws IOException {
        String t = new String(Files.readAllBytes(Paths.get("src/main/resources/templates/index.html")), StandardCharsets.UTF_8);
        assertTrue(t.contains("refreshQueueStatus(true);"), "페이지 로드 첫 조회는 silent 여야 한다");
        assertTrue(t.contains("if (body.getAttribute('data-state') !== 'idle')"), "idle 재렌더 생략 가드가 없다");
        assertTrue(t.contains(".queue-dot.idle {"), "idle 점 CSS 가 없다");
        assertFalse(t.contains("dot.style.background = '#10B981'"), "점 색을 인라인으로 다시 칠하면 서버 렌더와 어긋난다");
    }

    @Test
    @DisplayName("안내·경고 아이콘은 점을 원으로 그린다(길이 0.01 선 금지)")
    void bannerIconsDrawDotsAsCircles() {
        String html = page(true, null, 0);
        String intro = html.substring(html.indexOf("class=\"dashboard-intro\""), html.indexOf("</svg>", html.indexOf("class=\"dashboard-intro\"")));
        int w = html.indexOf("class=\"disk-warn-banner\"");
        assertTrue(w > 0, "디스크 경고 배너가 렌더되지 않음");
        String warn = html.substring(w, html.indexOf("</svg>", w));
        for (String svg : new String[]{intro, warn}) {
            assertFalse(svg.contains("12.01"), "점을 0.01 선으로 그리면 linecap 없이는 보이지 않는다: " + svg);
            assertTrue(svg.contains("<circle") && svg.contains("fill=\"#fff\""), svg);
            assertTrue(svg.contains("stroke-linecap=\"round\""), svg);
        }
    }

    @Test
    @DisplayName("분석 중인 힙 파일은 서버가 처음부터 '분석 중' 버튼(/analyze/{f})으로 그린다 — 일반 버튼 없음")
    void heapAnalyzingIsServerRendered() {
        Map<String, Object> m = DashboardDetectSummaryTest.dashboardModel();
        m.put("recentFiles", java.util.List.of(new com.heapdump.analyzer.model.dto.RecentFileItem(
                new com.heapdump.analyzer.model.HeapDumpFile("run.hprof", "/x/run.hprof", 1L << 20, 0L, false, 0L, 0L), "heap", "ANALYZING", false)));
        m.put("queueIdle", false); m.put("queueCurrent", "run.hprof"); m.put("queueWaiting", 0);
        String html = DashboardDetectSummaryTest.render("index", m);
        int a = html.indexOf("data-name=\"run.hprof\"");
        assertTrue(a > 0, "항목이 없다");
        String item = html.substring(a, html.indexOf("class=\"fb dl-btn\"", a));
        assertTrue(item.contains("href=\"/analyze/run.hprof\" class=\"fb analyzing\""), item);
        assertFalse(item.contains("/gc-log/analyze/"), "힙 항목이 GC 로그 경로로 간다: " + item);
        assertFalse(item.contains("class=\"fb p\"") || item.contains("class=\"fb v\""), "분석 중인데 일반 버튼이 있다: " + item);
    }

    @Test
    @DisplayName("Recent Files 제목의 (보이는 수 / 전체) 는 설정 개수를 따른다")
    void recentTitleFollowsLimit() {
        Map<String, Object> m = DashboardDetectSummaryTest.dashboardModel();
        m.put("recentCount", 12);   // 모델의 recentFiles 는 1건
        String html = DashboardDetectSummaryTest.render("index", m);
        assertTrue(html.contains("(1 / 12)"), "잘린 목록의 (n / 전체) 표기가 없다");
        m.put("recentCount", 1);
        assertTrue(DashboardDetectSummaryTest.render("index", m).contains("(1)"));
    }

    @Test
    @DisplayName("스크립트는 서버가 그린 '분석 중' 힙 항목으로 추적을 시작하고, 일반 버튼이 없으면 지우지 않는다")
    void scriptSeedsTrackedFromServer() throws IOException {
        String t = new String(Files.readAllBytes(Paths.get("src/main/resources/templates/index.html")), StandardCharsets.UTF_8);
        assertTrue(t.contains("document.querySelectorAll('.file-item[data-kind=\"heap\"] .fb.analyzing')"), "추적 시작값이 서버 렌더를 보지 않는다");
        assertTrue(t.contains("} else if (existing && primaries.length === 0) {"), "서버가 그린 분석 중 버튼을 지워 빈 버튼 칸이 생긴다");
    }
}
