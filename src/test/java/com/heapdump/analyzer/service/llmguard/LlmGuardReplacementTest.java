package com.heapdump.analyzer.service.llmguard;

import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.service.promptsecurity.PromptSecurityService;
import com.heapdump.analyzer.service.promptsecurity.PsMode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 사내 Prompt Security 가 켜지면 자체 입력 점검·출력 가림을 건너뛴다(사용자 결정 2026-12-21).
 * 대체 판정은 {@link PromptSecurityService#isActive()} — APP-ID 가 없으면 자체 점검이 계속 돈다(함정 127).
 */
class LlmGuardReplacementTest {

    private static final String RRN = "주민번호 900101-1234567 입니다";
    private PromptSecurityService ps;

    @AfterEach
    void tearDown() {
        if (ps != null) ps.shutdown();
    }

    private LlmGuardService guardWith(boolean enabled, String appId) {
        ps = new PromptSecurityService(new HeapDumpConfig(), null);
        PromptSecurityService.Settings s = new PromptSecurityService.Settings();
        s.enabled = enabled;
        s.mode = PsMode.DETECT;
        s.protectUrl = "http://127.0.0.1:1/api/protect";
        s.fileUrl = "http://127.0.0.1:1/api/sanitizeFile";
        s.appId = appId;
        ps.apply(s);
        LlmGuardService g = new LlmGuardService(null, null, null, ps);
        g.init();
        g.setSettings(true, true, true);
        return g;
    }

    private static List<Map<String, String>> msgs(String text) {
        List<Map<String, String>> l = new ArrayList<>();
        Map<String, String> m = new LinkedHashMap<>();
        m.put("role", "user");
        m.put("content", text);
        l.add(m);
        return l;
    }

    @Test
    @DisplayName("PS 활성 — 입력 점검·출력 가림·스트림 마스커·읽기 시점 가림이 모두 통과, 토글 값은 그대로")
    void replacedWhenActive() {
        LlmGuardService g = guardWith(true, "app-id-for-test-01");
        assertTrue(g.isReplacedByPromptSecurity());
        assertTrue(g.checkInput("u", msgs(RRN), null, null).passes());
        assertTrue(g.checkText("u", RRN, null).passes());
        assertEquals(RRN, g.maskForDisplay(RRN));
        assertTrue(g.maskText(RRN).isEmpty());
        StreamingMasker sm = g.newStreamMasker();
        String out = sm.push(RRN) + sm.flush();
        assertEquals(RRN, out);
        assertTrue(g.isInputCheckEnabled() && g.isOutputMaskEnabled(), "토글 값은 바꾸지 않는다(PS 를 끄면 즉시 복귀)");
        assertFalse(g.isInputCheckActive());
        assertFalse(g.isOutputMaskActive());
        // 출력 금지 지시문은 대체 대상이 아니다
        assertNotEquals("SP", g.decorateSystemPrompt("SP"));
        // 관리자 규칙 시험(preview)은 계속 동작
        assertNotEquals("ALLOW", g.preview(RRN, null).get("inputVerdict"));
    }

    @Test
    @DisplayName("PS 가 켜져 있어도 APP-ID 가 없으면(동작 안 함) 자체 점검이 계속 돈다")
    void notReplacedWithoutAppId() {
        LlmGuardService g = guardWith(true, null);
        assertFalse(g.isReplacedByPromptSecurity());
        assertFalse(g.checkText("u", RRN, null).passes());
        assertNotEquals(RRN, g.maskForDisplay(RRN));
    }

    @Test
    @DisplayName("PS 꺼짐 — 자체 점검 그대로")
    void notReplacedWhenDisabled() {
        LlmGuardService g = guardWith(false, "app-id-for-test-01");
        assertFalse(g.isReplacedByPromptSecurity());
        assertFalse(g.checkInput("u", msgs(RRN), null, null).passes());
        assertFalse(g.maskText(RRN).isEmpty());
    }
}
