package com.heapdump.analyzer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 보안 조치 S3-007 (2026-12-18) — 이스케이프가 빠졌던 네 곳.
 * LLM 연결 시험 응답(외부 엔드포인트가 정하는 model·error), 탐지 심각도(class 이름), 업로드 오류 문구(서버가 되돌린 파일명).
 */
class EscapeGapGuardTest {

    private static String read(String rel) throws IOException {
        return Files.readString(Path.of("src/main/resources", rel), StandardCharsets.UTF_8);
    }

    private static String between(String s, String from, String to) {
        int a = s.indexOf(from);
        assertTrue(a >= 0, "시작 표지 없음: " + from);
        int b = s.indexOf(to, a);
        assertTrue(b > a, "끝 표지 없음: " + to);
        return s.substring(a, b);
    }

    @Test
    @DisplayName("LLM 연결 시험: provider·model·error·예외 문구를 이스케이프하고 지연 시간은 숫자로만 넣는다")
    void llmTestConnectionEscaped() throws Exception {
        String block = between(read("templates/llm-settings.html"),
                "Common.fetchJSON('/api/llm/test-connection'", ".then(restore, restore)");
        assertTrue(block.contains("esc(d.provider"), block);
        assertTrue(block.contains("esc(d.model"), block);
        assertTrue(block.contains("esc(d.error"), block);
        assertTrue(block.contains("Common.escHtml(e.message)"), block);
        assertTrue(block.contains("Number(d.latencyMs)"), block);
        assertFalse(block.matches("(?s).*\\+ \\(?d\\.(provider|model|error)\\b.*"), "맨몸 값 이어 붙이기가 남았다: " + block);
        assertFalse(block.contains("+ e.message"), block);
    }

    @Test
    @DisplayName("최근 탐지: 심각도는 허용 목록(critical·high·medium·low)만 class 에 쓴다")
    void detectionSeverityWhitelisted() throws Exception {
        String html = read("templates/history.html");
        assertTrue(html.contains("var DET_SEVERITIES = ['critical', 'high', 'medium', 'low'];"));
        String block = between(html, "function applyRecent(items)", "list.innerHTML = html;");
        int guard = block.indexOf("DET_SEVERITIES.indexOf(sev) < 0");
        int sink = block.indexOf("dds-' + sev + '");
        assertTrue(guard > 0 && sink > guard, "허용 목록 검사가 class 조립보다 앞에 있어야 한다");
    }

    @Test
    @DisplayName("업로드 대기열: 상태 문구(서버 오류 메시지 포함)를 이스케이프한다")
    void uploadQueueLabelEscaped() throws Exception {
        String js = read("static/js/upload-queue.js");
        assertTrue(js.contains("'<span class=\"uq-status ' + cls + '\">' + escapeHtml(label) + '</span>"));
        assertFalse(js.contains("'\">' + label + '</span>"), "맨몸 label 이 남았다");
    }
}
