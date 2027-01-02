package com.heapdump.analyzer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/** 서버가 거부한 이유가 화면에 그대로 나오는가 (2027-01-02, v2.8.3) — 동작은 헤드리스 Chrome 으로 확인했다. */
class RejectMessageFrontTest {

    private static String read(String path) throws IOException {
        try (InputStream in = RejectMessageFrontTest.class.getResourceAsStream(path)) {
            assertNotNull(in, path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    @DisplayName("AI 채팅 두 화면 — 413 은 '네트워크 오류' 가 아니라 공용 안내 문구로 보인다")
    void chatTooLarge() throws Exception {
        assertTrue(read("/static/js/common.js").contains("if (status === 413) err.userMessage = '대화나 첨부가 너무 큽니다."));
        for (String p : new String[]{"/static/js/analyze.js", "/templates/ai-chat.html"}) {
            String s = read(p);
            assertTrue(s.contains("throw Common.chatHttpError(response.status)"), p);
            assertTrue(s.contains("e.userMessage || ('네트워크 오류: ' + e.message)"), p);
        }
    }

    @Test
    @DisplayName("계정 신청 — 서버가 error 로 준 문구도 보인다")
    void signupShowsServerError() throws Exception {
        assertTrue(read("/templates/login.html").contains("res.body.message || res.body.error"));
    }

    @Test
    @DisplayName("힙 분석 거부 — 시작하지 않은 것은 '단계에서 실패' 로 표시하지 않는다")
    void queueRejectIsNotAStepFailure() throws Exception {
        String s = read("/templates/progress.html");
        int a = s.indexOf("if (status === 'ERROR' && data.notStarted)");
        int b = s.indexOf("} else if (status === 'ERROR') {", a);
        assertTrue(a > 0 && b > a);
        assertTrue(s.substring(a, b).contains("errorFailedStep.textContent = '';"));
    }
}
