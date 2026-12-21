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

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * llm-settings.html 템플릿 렌더 스모크 (2026-08-12).
 *
 * <p>방어 대상: Thymeleaf 3 는 <b>{@code th:inline} 이 없는 평범한 {@code <script>} 안에서도</b>
 * 여는 대괄호 2연속({@code [[})을 인라인 표현식 시작으로 해석한다. 파싱이 실패하면 응답이 이미
 * chunked 로 나가던 중이라 종료 마커가 없어 브라우저에는 {@code ERR_INCOMPLETE_CHUNKED_ENCODING}
 * 빈 화면만 뜬다 — 정적 픽스처 검증으로는 절대 못 잡는 부류다.
 *
 * <p>여기서는 SpringTemplateEngine 없이 순수 Thymeleaf 엔진으로 템플릿을 직접 렌더해
 * <b>파싱 단계</b>만 확인한다. 배너 fragment 의 {@code sec:} 속성은 미등록 dialect 라 그대로
 * 통과하므로 별도 스텁이 필요 없다.
 */
class LlmSettingsTemplateSmokeTest {

    /** {@code ${_csrf.token}} / {@code ${_csrf.headerName}} 해석용 최소 스텁. */
    public static final class CsrfStub {
        public String getToken()      { return "test-token"; }
        public String getHeaderName() { return "X-CSRF-TOKEN"; }
        public String getParameterName() { return "_csrf"; }
    }

    private static String render(String template, Map<String, Object> model) {
        ClassLoaderTemplateResolver resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode(TemplateMode.HTML);
        resolver.setCharacterEncoding("UTF-8");

        // 순수 TemplateEngine 은 OGNL 을 요구한다 — Boot 와 동일하게 SpEL 을 쓰는
        // SpringTemplateEngine 을 사용하고, SpEL 평가 컨텍스트를 직접 넣어준다.
        SpringTemplateEngine engine = new SpringTemplateEngine();
        engine.setTemplateResolver(resolver);

        // 배너 fragment 가 @{/logout} 같은 컨텍스트 상대 링크를 쓰므로 IWebContext 가 필요하다.
        // (없으면 배너에서 렌더가 중단돼 정작 검사하려는 본문까지 도달하지 못한다)
        JakartaServletWebApplication app = JakartaServletWebApplication.buildApplication(new MockServletContext());
        IWebExchange exchange = app.buildExchange(new MockHttpServletRequest(), new MockHttpServletResponse());

        WebContext ctx = new WebContext(exchange);
        ctx.setVariable(ThymeleafEvaluationContext.THYMELEAF_EVALUATION_CONTEXT_CONTEXT_VARIABLE_NAME,
                new ThymeleafEvaluationContext(new StaticApplicationContext(), null));
        model.forEach(ctx::setVariable);
        return engine.process(template, ctx);
    }

    @Test
    @DisplayName("llm-settings.html 이 파싱/렌더된다 (Rate Limit 카드 포함)")
    void llmSettingsRenders() {
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("_csrf", new CsrfStub());
        model.put("isAdmin", true);

        String html = render("llm-settings", model);

        assertTrue(html.contains("Rate Limit"), "Rate Limit 카드가 렌더되지 않았다");
        assertTrue(html.contains("id=\"rlPerSecond\""));
        assertTrue(html.contains("id=\"rlPerMinute\""));
        assertTrue(html.contains("id=\"rlPerDay\""));
        assertTrue(html.contains("id=\"rlConcurrent\""));
        assertTrue(html.contains("/api/llm/ratelimit"), "저장 엔드포인트 호출부가 없다");
        // 파싱이 중간에 끊기면 여기까지 오지 못한다 — 운영에서는 ERR_INCOMPLETE_CHUNKED_ENCODING 로 나타난다.
        assertTrue(html.trim().endsWith("</html>"), "문서 끝까지 렌더되지 않았다 (파싱 중단 의심)");
        assertFalse(html.contains("th:replace"), "미처리 th:replace 가 남았다");
        assertTrue(html.contains("test-token"), "CSRF meta 가 렌더되지 않았다");
    }

    @Test
    @DisplayName("Save Config / Test Connection 은 같은 높이로 렌더된다")
    void actionButtonsShareOneSizeRule() {
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("_csrf", new CsrfStub());
        model.put("isAdmin", true);

        String html = render("llm-settings", model);

        // rag-settings 와 같은 결함이 여기도 있었다 — border 가 secondary 에만 있어 2px 차이.
        // 두 설정 화면이 나란히 쓰이므로 규약도 같이 유지한다.
        assertTrue(html.contains(".btn-primary, .btn-secondary {"),
                "버튼 치수 규칙이 한 곳에 모여 있지 않다");
        assertTrue(html.contains("border: 1px solid transparent"),
                ".btn-primary 에 1px transparent border 가 없다 — secondary 만 2px 커진다");
        assertTrue(html.matches("(?s).*<button[^>]*btn-act[^>]*>Save Config</button>.*")
                && html.matches("(?s).*<button[^>]*btn-act[^>]*>Test Connection</button>.*"),
                "액션 버튼이 공통 .btn-act 를 쓰지 않는다");
        assertFalse(html.contains("style=\"padding:8px 20px;font-size:13px\""),
                "인라인 치수가 남아 있다");
    }

    @Test
    @DisplayName("비-ADMIN 렌더도 파싱된다 (읽기 전용 배너 경로)")
    void llmSettingsRendersForNonAdmin() {
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("_csrf", new CsrfStub());
        model.put("isAdmin", false);

        String html = render("llm-settings", model);

        assertTrue(html.contains("읽기 전용"), "비-ADMIN 안내 배너가 없다");
        assertTrue(html.contains("Rate Limit"));
    }

    @Test
    @DisplayName("관리자 화면 — 탭 4개·민감정보 탐지/Prompt Security/탐지 이력 패널·규칙 모달·관리 스크립트가 렌더된다")
    void adminHasGuardTabs() {
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("_csrf", new CsrfStub());
        model.put("isAdmin", true);
        String html = render("llm-settings", model);

        assertTrue(html.contains("id=\"tab-config\"") && html.contains("id=\"tab-guard\"")
                && html.contains("id=\"tab-ps\"") && html.contains("id=\"tab-guard-log\""), "탭 4개가 없다");
        // 사내 Prompt Security 탭(2026-12-21) — 패널·스크립트·대체 안내·PS 통계 카드
        assertTrue(html.contains("id=\"panel-ps\""), "Prompt Security 패널이 없다");
        assertTrue(html.contains("/js/prompt-security-admin.js"), "Prompt Security 관리 스크립트가 없다");
        assertTrue(html.indexOf("/js/llm-guard-admin.js") < html.indexOf("/js/prompt-security-admin.js"),
                "탭 전환 스크립트(llm-guard-admin.js)가 먼저 로드돼야 한다");
        assertTrue(html.contains("id=\"lgReplacedNote\"") && html.contains("id=\"lgStatPs\""), "대체 안내·PS 통계 카드가 없다");
        assertTrue(html.contains("value=\"PS_BLOCKED\""), "이력 조치 필터에 PS 항목이 없다");
        assertTrue(html.contains("id=\"psAppId\"") && html.contains("type=\"password\" id=\"psAppId\""),
                "APP-ID 칸은 password 형식이어야 한다");
        assertTrue(html.contains("id=\"panel-guard\""), "민감정보 탐지 패널이 없다");
        assertTrue(html.contains("id=\"panel-guard-log\""), "탐지 이력 패널이 없다");
        assertTrue(html.contains("id=\"lgRuleModal\""), "규칙 모달이 없다");
        assertTrue(html.contains("/js/llm-guard-admin.js"), "관리 스크립트가 없다");
        assertTrue(html.contains("/css/llm-guard-admin.css"), "관리 스타일이 없다");
        assertTrue(html.contains("1년 보관 후 자동 삭제"), "보관 안내가 없다");
        assertTrue(html.matches("(?s).*<div id=\"panel-config\" class=\"tab-panel active\".*"),
                "설정 패널이 서버에서 active 로 렌더되지 않았다");
        // 규칙 모달은 .container 밖 — 비-ADMIN 읽기 전용 IIFE 와 무관해야 한다
        int containerEnd = html.indexOf("<!-- 규칙 모달");
        assertTrue(containerEnd > html.indexOf("id=\"panel-guard-log\""));
        assertTrue(html.trim().endsWith("</html>"), "문서 끝까지 렌더되지 않았다");
    }

    @Test
    @DisplayName("일반 사용자 HTML 에는 민감정보 탐지 탭의 마크업·스크립트·API 경로가 0건이고 설정 패널은 active")
    void nonAdminHasNoGuardMarkup() {
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("_csrf", new CsrfStub());
        model.put("isAdmin", false);
        String html = render("llm-settings", model);

        assertFalse(html.contains("llm-guard-admin"), "관리 스크립트·스타일이 일반 사용자에게 내려간다");
        assertFalse(html.contains("/api/admin/llm-guard"), "관리 API 경로가 일반 사용자 HTML 에 있다");
        assertFalse(html.contains("panel-guard"), "탐지 패널 마크업이 일반 사용자 HTML 에 있다");
        assertFalse(html.contains("lgRuleModal"), "규칙 모달이 일반 사용자 HTML 에 있다");
        assertFalse(html.contains("prompt-security-admin"), "Prompt Security 관리 스크립트가 일반 사용자에게 내려간다");
        assertFalse(html.contains("/api/admin/prompt-security"), "Prompt Security 관리 API 경로가 일반 사용자 HTML 에 있다");
        assertFalse(html.contains("panel-ps") || html.contains("psAppId"), "Prompt Security 패널이 일반 사용자 HTML 에 있다");
        assertFalse(html.contains("role=\"tablist\""), "탭 바가 일반 사용자 HTML 에 있다");
        assertTrue(html.matches("(?s).*<div id=\"panel-config\" class=\"tab-panel active\".*"),
                "일반 사용자 설정 패널이 active 가 아니다 — JS 없이 빈 화면이 된다");
        assertTrue(html.trim().endsWith("</html>"));
    }
}
