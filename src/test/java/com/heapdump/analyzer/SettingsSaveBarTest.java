package com.heapdump.analyzer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.thymeleaf.context.WebContext;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.spring6.expression.ThymeleafEvaluationContext;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;
import org.thymeleaf.web.IWebExchange;
import org.thymeleaf.web.servlet.JakartaServletWebApplication;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** /settings/llm · /settings/rag 의 하단 고정 저장 바와 저장하지 않은 변경 경고 (2026-12-25, 함정 149). */
class SettingsSaveBarTest {

    private static final String[] PAGES = {"llm-settings", "rag-settings"};

    private static String render(String template, boolean admin) {
        ClassLoaderTemplateResolver r = new ClassLoaderTemplateResolver();
        r.setPrefix("templates/");
        r.setSuffix(".html");
        r.setTemplateMode(TemplateMode.HTML);
        r.setCharacterEncoding("UTF-8");
        SpringTemplateEngine engine = new SpringTemplateEngine();
        engine.setTemplateResolver(r);
        JakartaServletWebApplication app = JakartaServletWebApplication.buildApplication(new MockServletContext());
        IWebExchange exchange = app.buildExchange(new MockHttpServletRequest(), new MockHttpServletResponse());
        WebContext ctx = new WebContext(exchange);
        ctx.setVariable(ThymeleafEvaluationContext.THYMELEAF_EVALUATION_CONTEXT_CONTEXT_VARIABLE_NAME,
                new ThymeleafEvaluationContext(new StaticApplicationContext(), null));
        ctx.setVariable("_csrf", Map.of("token", "test-token", "headerName", "X-CSRF-TOKEN", "parameterName", "_csrf"));
        ctx.setVariable("isAdmin", admin);
        ctx.setVariable("ragEnabled", true);
        return engine.process(template, ctx);
    }

    private static String res(String path) throws IOException {
        try (InputStream in = SettingsSaveBarTest.class.getResourceAsStream(path)) {
            assertNotNull(in, path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static int count(String s, String needle) {
        return s.split(java.util.regex.Pattern.quote(needle), -1).length - 1;
    }

    @Test
    @DisplayName("저장·시험 버튼은 설정 탭 안의 하단 고정 바에 있다 — 다른 탭에서는 패널과 함께 숨는다")
    void barLivesInConfigPanel() throws IOException {
        for (String p : PAGES) {
            String html = render(p, true);
            int panel = html.indexOf("id=\"panel-config\"");
            int bar = html.indexOf("<div class=\"save-bar\">");
            int nextPanel = html.indexOf("class=\"tab-panel\"", panel + 10);
            assertTrue(panel > 0 && bar > panel && nextPanel > bar, p + " — 저장 바가 설정 패널 밖에 있다");
            assertEquals(1, count(html, "<div class=\"save-bar\">"), p);
            String body = html.substring(bar, nextPanel);
            assertTrue(body.contains("Test Connection") && body.contains("btn-primary btn-act"), p + " — 버튼이 바 밖에 있다");
            assertTrue(html.contains("/css/save-bar.css?v=") && html.contains("/js/settings-dirty.js?v="), p);
            assertTrue(html.indexOf("/js/settings-dirty.js") < html.indexOf("SettingsDirty.watch("), p + " — 모듈이 먼저 실려야 한다");
        }
        assertTrue(res("/static/css/save-bar.css").matches("(?s).*\\.save-bar \\{ position: fixed;.*"));
    }

    @Test
    @DisplayName("일반 사용자 화면에는 저장 바가 없다")
    void nonAdminHasNoBar() {
        for (String p : PAGES) {
            String html = render(p, false);
            assertFalse(html.contains("<div class=\"save-bar\">"), p);
            assertTrue(html.trim().endsWith("</html>"), p);
        }
    }

    @Test
    @DisplayName("이탈 경고 — 기본 경고·배너 스피너 가드·링크 확인 창이 같은 판정을 쓰고 세션 만료 이동에는 빠진다")
    void leaveWarningContract() throws IOException {
        String js = res("/static/js/settings-dirty.js");
        assertTrue(js.contains("registerUnloadGuard(willWarn)"), "가드가 없으면 '취소' 뒤 스피너가 무한 회전한다(함정 36)");
        String unload = js.substring(js.indexOf("addEventListener('beforeunload'"));
        unload = unload.substring(0, unload.indexOf("});"));
        assertTrue(unload.indexOf("isExpiring()") > 0 && unload.indexOf("isExpiring()") < unload.indexOf("willWarn()"),
                "세션 만료 이동을 막으면 자동 로그아웃이 무산된다");
        assertTrue(js.contains("_isNavigatingClick(e, a)"));
    }

    @Test
    @DisplayName("저장 단위마다 등록·불러온 뒤 기준·저장 뒤 기준이 모두 있다")
    void everyUnitIsMarkedAfterLoadAndSave() throws IOException {
        String llm = res("/templates/llm-settings.html");
        for (String u : new String[]{"config", "key", "rate", "prompt"}) {
            assertTrue(llm.contains("SettingsDirty.watch({ id: '" + u + "'"), u);
        }
        assertTrue(llm.contains("LLM_UNITS.forEach(function(u) { SettingsDirty.mark(u); })"));
        assertTrue(llm.contains("SettingsDirty.mark('config', sent)") && llm.contains("SettingsDirty.mark('prompt', sent)")
                && llm.contains("SettingsDirty.mark('rate')"));
        String rag = res("/templates/rag-settings.html");
        assertTrue(rag.contains("SettingsDirty.watch({ id: 'rag'") && rag.contains("SettingsDirty.mark('rag');")
                && rag.contains("SettingsDirty.mark('rag', sent)"));
        String guard = res("/static/js/llm-guard-admin.js");
        assertTrue(guard.contains("SettingsDirty.watch({ id: 'guard'") && guard.contains("SettingsDirty.mark('guard');")
                && guard.contains("SettingsDirty.mark('guard', sent)"));
        String ps = res("/static/js/prompt-security-admin.js");
        assertTrue(ps.contains("SettingsDirty.watch({ id: 'ps'") && ps.contains("SettingsDirty.mark('ps')"));
    }

    @Test
    @DisplayName("시크릿 입력칸은 브라우저 자동 채움을 막는다 — 채워지면 고치지 않아도 변경으로 잡히고 그대로 저장된다")
    void secretInputsRefuseAutofill() throws IOException {
        for (String p : PAGES) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("<input type=\"password\"[^>]*>").matcher(res("/templates/" + p + ".html"));
            int n = 0;
            while (m.find()) {
                n++;
                assertTrue(m.group().contains("autocomplete=\"new-password\""), p + ": " + m.group());
            }
            assertTrue(n > 0, p);
        }
    }
}
