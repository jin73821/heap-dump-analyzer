package com.heapdump.analyzer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * /settings/llm > Prompt Security 탭 — 문구·구분선·사용 토글 즉시 반영 (2026-12-22).
 * JS 러너가 없어 정적으로 지킨다(동작은 헤드리스 Chrome 으로 실측했다).
 */
class PromptSecurityToggleTest {

    private static String res(String path) throws IOException {
        try (InputStream in = PromptSecurityToggleTest.class.getResourceAsStream(path)) {
            assertNotNull(in, path + " 없음");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String between(String s, String from, String to) {
        int a = s.indexOf(from);
        assertTrue(a >= 0, from + " 이 없다");
        int b = s.indexOf(to, a);
        assertTrue(b > a, to + " 이 없다");
        return s.substring(a, b);
    }

    @Test
    @DisplayName("안내 문구와 구분선 3곳(검사 대상·연결 시간 초과·SSL 인증서 검증 위)")
    void textAndSeparators() throws IOException {
        String panel = between(res("/templates/llm-settings.html"), "id=\"panel-ps\"", "id=\"panel-guard-log\"");
        assertTrue(panel.contains("Prompt Security로 AI에 보내는 프롬프트, AI 응답, 채팅 첨부 파일을 검사합니다."));
        assertFalse(panel.contains("정보보호본부"));
        assertEquals(3, panel.split("ps-sep", -1).length - 1, "구분선은 3곳이다");
        assertTrue(panel.matches("(?s).*ps-sep\">\\s*<span class=\"lg-label\">검사 대상</span>.*"));
        assertTrue(panel.matches("(?s).*ps-nums ps-sep\">\\s*<div><label for=\"psConnectTimeout\">.*"));
        assertTrue(panel.matches("(?s).*setting-row ps-sep\"[^>]*>\\s*<div>\\s*<div class=\"setting-label\">SSL 인증서 검증.*"));
        assertTrue(res("/static/css/llm-guard-admin.css").contains(".ps-form .ps-sep {"));
    }

    @Test
    @DisplayName("켜기 — 필수값이 빠지면 저장하지 않고 안내, 다 있으면 바로 저장하고 모달")
    void turnOnSavesOnlyWhenComplete() throws IOException {
        String js = res("/static/js/prompt-security-admin.js");
        String on = between(js, "function turnOn()", "function turnOff()");
        int miss = on.indexOf("noticeMissing(miss)");
        int ret = on.indexOf("return;", miss);
        int post = on.indexOf("post(payload(false), noticeOn");
        assertTrue(miss > 0 && ret > miss && post > ret, "빠진 값이 있으면 저장 앞에서 끝나야 한다");
        String need = between(js, "function missingFields()", "function noticeMissing(");
        for (String id : new String[]{"psProtectUrl", "psFileUrl", "psAppId",
                "psConnectTimeout", "psReadTimeout", "psFileMaxWait"}) {
            assertTrue(need.contains("'" + id + "'"), id + " 검사가 없다");
        }
        assertFalse(need.contains("psFilePolicy"), "파일 정책 이름은 선택 항목이다");
        assertTrue(js.contains("$('psEnabled').addEventListener('change', toggleEnabled)"));
        assertTrue(res("/templates/llm-settings.html").contains("id=\"psNoticeModal\""));
    }

    @Test
    @DisplayName("동작 모드는 표시만 한다 — 고르는 입력칸이 없고 저장 본문에도 싣지 않는다")
    void modeIsDisplayOnly() throws IOException {
        String panel = between(res("/templates/llm-settings.html"), "id=\"panel-ps\"", "id=\"panel-guard-log\"");
        assertTrue(panel.contains("id=\"psModeText\""));
        assertFalse(panel.contains("name=\"psMode\""), "모드를 고르는 입력칸이 남아 있다");
        String js = res("/static/js/prompt-security-admin.js");
        assertFalse(between(js, "function payload(forTest)", "function load()").contains("mode"), "서버가 400 으로 거부한다");
        assertTrue(between(js, "function fill(d)", "function syncControls()").contains("$('psModeText').textContent"));
    }

    @Test
    @DisplayName("끄기 — 사용 여부만 보내고 하위 항목을 잠근다. APP-ID 지우기는 꺼진 상태에서만 되므로 잠그지 않는다")
    void turnOffLocksChildren() throws IOException {
        String js = res("/static/js/prompt-security-admin.js");
        assertTrue(between(js, "function turnOff()", "/** 폼").contains("post({ enabled: false }"),
                "저장하지 않은 입력이 끄기와 함께 저장되면 안 된다");
        assertTrue(js.contains("var OFF_TEXT = '<b>이제 Prompt Security 로 LLM 입출력을 탐지할 수 없습니다.</b>'"));
        assertEquals(2, between(js, "function turnOff()", "/** 폼").split("OFF_TEXT", -1).length - 1,
                "저장된 사용 끄기·저장 전 켜기 취소 모두 탐지 불가를 알려야 한다");
        assertTrue(between(js, "function noticeOn(d)", "function toggleEnabled()").contains("detectText(d)"), "켜기 탐지 안내가 없다");
        String sync = between(js, "function syncControls()", "function setBusy(");
        assertTrue(sync.contains("querySelectorAll('input').forEach(function (el) { el.disabled = !open; })"));
        assertTrue(sync.contains("$('psClearAppId').disabled = !current || busy"));
        String fill = between(js, "function fill(d)", "function syncControls()");
        assertTrue(fill.contains("syncControls();"), "설정을 채운 뒤 잠금 상태를 맞춰야 한다");
    }
}
