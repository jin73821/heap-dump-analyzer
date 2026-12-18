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
 * Transfer Logs(/servers/logs) 표 열 고정 (2026-12-18, FRONTEND.md 함정 116).
 *
 * <p>자동 레이아웃이라 새로고침 때 로딩 문구 → 행 → 고정폭 글꼴 적용마다 열 폭을 다시 계산해 열이 두 번 옮겨 갔고,
 * 세로 스크롤바가 늦게 생겨 한 번 더 움직였다. 되돌아가면 "새로고침 때 열이 흔들린다" 로만 나타나므로 정적으로 막아 둔다
 * (동작은 운영에서 헤드리스로 rAF 마다 머리글 칸 위치를 재 확인).
 */
class ServerLogsTableLayoutTest {

    private static String html() throws IOException {
        try (InputStream in = ServerLogsTableLayoutTest.class.getResourceAsStream("/templates/server-logs.html")) {
            assertNotNull(in, "server-logs.html 없음");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    @DisplayName("열 폭은 머리글이 정한다 — 고정 레이아웃, 파일명만 폭 없음, 칸 안 글자는 칸을 넘지 않는다")
    void headerDefinesColumnWidths() throws IOException {
        String h = html();
        assertTrue(h.contains(".ltable { table-layout: fixed; min-width: 1100px; }"), "고정 레이아웃이 빠졌다");
        String[] fixed = {"c-id", "c-status", "c-server", "c-path", "c-size", "c-start", "c-dur", "c-err"};
        for (String c : fixed) {
            assertTrue(h.contains(".ltable th." + c), c + " 폭 규칙이 없다");
            assertTrue(h.contains("<th class=\"" + c), c + " 머리글 칸에 폭 클래스가 없다");
        }
        // 파일명 열은 폭을 주지 않아 남는 공간을 가진다
        assertTrue(h.contains("<th class=\"sortable\" data-sort-key=\"filename\""), "파일명 머리글에 폭 클래스가 붙었다");

        // 칸 안 이름·경로·서버는 칸 폭(100%)까지만 — px 상한이 칸보다 크면 고정 레이아웃에서 옆 칸으로 넘친다
        assertFalse(h.contains("max-width: 240px") || h.contains("max-width: 320px")
                || h.contains("max-width: 360px") || h.contains("max-width: 480px"),
                "이름·경로에 px 폭 상한이 남았다(마우스를 올리면 열이 바뀌던 원인)");
        assertTrue(h.contains("'<td><span class=\"name-line\">' + typeBadge(t.fileType)"), "파일명 칸이 배지와 한 줄(flex)이 아니다");
        assertTrue(h.contains(".ltable td.td-mono, .ltable td.td-num { overflow: hidden; text-overflow: ellipsis;"), "숫자·날짜 칸 넘침 방지가 없다");
    }

    @Test
    @DisplayName("로딩·결과 없음·실패 문구는 표 밖 #logsMsg — 표 안 colspan 행은 숨은 열 때문에 빈 열을 만든다")
    void messagesLiveOutsideTable() throws IOException {
        String h = html();
        assertFalse(h.contains("<td colspan"), "표 안 colspan 문구 행이 남아 있다(마크업·JS 문자열)");
        int tableClose = h.indexOf("</table>", h.indexOf("id=\"logsTable\""));
        int msg = h.indexOf("<div id=\"logsMsg\"");
        assertTrue(tableClose > 0 && msg > tableClose, "문구 블록이 표 밖(뒤)에 있어야 한다");
        assertTrue(h.contains("<tbody id=\"logsTableBody\"></tbody>"), "첫 렌더의 tbody 는 비어 있어야 한다");
        assertTrue(h.contains("setTableMessage('empty-state', msg);") && h.contains("setTableMessage(null);")
                && h.contains("setTableMessage('empty-state', '불러오기 실패: ' + escapeHtml(e.message));"),
                "결과 없음·행 표시·실패가 모두 표 밖 문구를 거쳐야 한다");
    }

    @Test
    @DisplayName("세로 스크롤바를 처음부터 둔다 — 행이 들어오며 스크롤바가 생기면 열·상단바가 옮겨 간다")
    void scrollbarAlwaysPresent() throws IOException {
        assertTrue(html().contains("html { overflow-y: scroll; }"), "세로 스크롤바 고정이 빠졌다");
    }
}
