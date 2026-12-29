package com.heapdump.analyzer;

import com.heapdump.analyzer.model.dto.CoreFileRow;
import com.heapdump.analyzer.model.entity.User;
import com.heapdump.analyzer.repository.UserRepository;
import com.heapdump.analyzer.service.CoreFileListBuilder;
import com.heapdump.analyzer.service.MemoHistoryService;
import com.heapdump.analyzer.service.UserService;
import com.heapdump.analyzer.service.UserService.IntroPage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.thymeleaf.context.WebContext;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.spring6.expression.ThymeleafEvaluationContext;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;
import org.thymeleaf.web.IWebExchange;
import org.thymeleaf.web.servlet.JakartaServletWebApplication;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 화면 소개 모달 (2026-12-24) — 코어 덤프 · GC 로그 · 스레드 덤프 · sosreport 목록 화면 공용.
 *
 * <p>고정하는 계약:
 * <ul>
 *   <li>'더 이상 보지 않기' 는 브라우저가 아니라 <b>계정</b>(users.*_intro_hidden_at)에 화면별로 남는다 — 미설정(null)은 '띄운다'</li>
 *   <li>서버가 {@code <body data-page-intro>} 로 표시 여부를 알리고, 값이 없으면(모델 누락) 띄우지 않는다</li>
 *   <li>네 화면 모두 상단바 제목 바로 뒤에 도움말 버튼, 본문 끝에 4장짜리 모달, 화면 키가 {@link IntroPage} 와 같다</li>
 *   <li>화면 스크립트는 계정 API 로 저장하고 브라우저 저장소를 쓰지 않는다</li>
 * </ul>
 * {@code -Dpageintro.render.dump=<디렉토리>} 를 주면 렌더 결과를 화면 키 이름으로 남긴다(헤드리스 화면 확인용).
 */
class PageIntroModalTest {

    public static final class CsrfStub {
        public String getToken()         { return "test-token"; }
        public String getHeaderName()    { return "X-CSRF-TOKEN"; }
        public String getParameterName() { return "_csrf"; }
    }

    private static User user() {
        User u = new User();
        u.setUsername("alice");
        return u;
    }

    private static UserService service(UserRepository repo) {
        return new UserService(repo, mock(PasswordEncoder.class), mock(MemoHistoryService.class),
                mock(com.heapdump.analyzer.repository.AiChatSessionRepository.class),
                mock(com.heapdump.analyzer.repository.AiChatMessageRepository.class));
    }

    private static LocalDateTime hiddenAt(User u, IntroPage page) {
        switch (page) {
            case CORE:       return u.getCoreIntroHiddenAt();
            case GCLOG:      return u.getGclogIntroHiddenAt();
            case THREADDUMP: return u.getThreaddumpIntroHiddenAt();
            default:         return u.getSosreportIntroHiddenAt();
        }
    }

    /** 화면 키 → 템플릿 · 빈 목록 모델 · 상단바 제목. */
    private static String template(IntroPage page) {
        switch (page) {
            case CORE:       return "core-dump/index";
            case GCLOG:      return "gc-log/index";
            case THREADDUMP: return "thread-dump/index";
            default:         return "sosreport/index";
        }
    }

    private static String topbarTitle(IntroPage page) {
        switch (page) {
            case CORE:       return "코어 덤프 분석";
            case GCLOG:      return "GC 로그 분석";
            case THREADDUMP: return "스레드 덤프 분석";
            default:         return "sosreport 분석";
        }
    }

    private static Map<String, Object> model(IntroPage page) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("_csrf", new CsrfStub());
        m.put("isAdmin", false);
        m.put("maxBytes", 1024L * 1024);
        switch (page) {
            case CORE: {
                List<CoreFileRow> rows = List.of();
                m.put("coreFiles", rows);
                m.put("coreRepeatGroups", CoreFileListBuilder.repeatGroups(rows));
                break;
            }
            case GCLOG:
                m.put("gcLogFiles", List.of());
                m.put("history", List.of());
                break;
            case THREADDUMP:
                m.put("files", List.of());
                m.put("history", List.of());
                m.put("memberRows", List.of());
                m.put("claimed", java.util.Set.of());
                break;
            default:
                m.put("files", List.of());
        }
        return m;
    }

    private static String render(IntroPage page, Boolean show) {
        ClassLoaderTemplateResolver resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode(TemplateMode.HTML);
        resolver.setCharacterEncoding("UTF-8");
        SpringTemplateEngine engine = new SpringTemplateEngine();
        engine.setTemplateResolver(resolver);
        JakartaServletWebApplication app = JakartaServletWebApplication.buildApplication(new MockServletContext());
        IWebExchange exchange = app.buildExchange(new MockHttpServletRequest(), new MockHttpServletResponse());
        WebContext ctx = new WebContext(exchange);
        ctx.setVariable(ThymeleafEvaluationContext.THYMELEAF_EVALUATION_CONTEXT_CONTEXT_VARIABLE_NAME,
                new ThymeleafEvaluationContext(new StaticApplicationContext(), null));
        model(page).forEach(ctx::setVariable);
        if (show != null) ctx.setVariable("pageIntroShow", show);
        return engine.process(template(page), ctx);
    }

    private static int count(String html, String needle) {
        return html.split(java.util.regex.Pattern.quote(needle), -1).length - 1;
    }

    // ── 계정별 저장 ─────────────────────────────────────

    @ParameterizedTest
    @EnumSource(IntroPage.class)
    @DisplayName("미설정(null) 계정은 소개를 띄우고, 숨김은 그 화면 열에만 시각을 남기며 해제는 null 로 되돌린다")
    void savesAndClearsPerPage(IntroPage page) {
        assertFalse(UserService.isIntroHidden(user(), page));
        assertTrue(UserService.isIntroHidden(null, page), "계정을 모르면 띄우지 않는다");

        UserRepository repo = mock(UserRepository.class);
        User u = user();
        when(repo.findByUsername("alice")).thenReturn(Optional.of(u));
        UserService svc = service(repo);

        svc.saveIntroHidden("alice", page, true);
        assertNotNull(hiddenAt(u, page));
        for (IntroPage other : IntroPage.values()) {
            if (other != page) assertNull(hiddenAt(u, other), page + " 를 숨겼는데 " + other + " 도 숨겨졌다");
        }
        assertFalse(svc.shouldShowIntro("alice", page));

        svc.saveIntroHidden("alice", page, false);
        assertNull(hiddenAt(u, page));
        assertTrue(svc.shouldShowIntro("alice", page));
        verify(repo, times(2)).save(u);
    }

    @Test
    @DisplayName("값이 이미 같으면 저장하지 않는다 — 처음 숨긴 시각이 유지된다")
    void sameValueIsNoOp() {
        UserRepository repo = mock(UserRepository.class);
        User u = user();
        LocalDateTime first = LocalDateTime.of(2026, 12, 24, 9, 0);
        u.setGclogIntroHiddenAt(first);
        when(repo.findByUsername("alice")).thenReturn(Optional.of(u));

        service(repo).saveIntroHidden("alice", IntroPage.GCLOG, true);

        assertEquals(first, u.getGclogIntroHiddenAt());
        verify(repo, never()).save(any());
    }

    @Test
    @DisplayName("계정이 없거나 조회가 실패하면 띄우지 않는다 — 화면은 그대로 열려야 한다")
    void lookupFailureMeansNoIntro() {
        UserRepository repo = mock(UserRepository.class);
        when(repo.findByUsername("ghost")).thenReturn(Optional.empty());
        when(repo.findByUsername("boom")).thenThrow(new IllegalStateException("db down"));
        UserService svc = service(repo);

        assertFalse(svc.shouldShowIntro("ghost", IntroPage.CORE));
        assertFalse(svc.shouldShowIntro("boom", IntroPage.SOSREPORT));
        assertFalse(svc.shouldShowIntro(null, IntroPage.GCLOG));
    }

    @Test
    @DisplayName("화면 키는 네 가지뿐이고 모르는 키는 거부된다")
    void pageKeys() {
        assertEquals(IntroPage.CORE, IntroPage.ofKey("core").orElseThrow());
        assertEquals(IntroPage.GCLOG, IntroPage.ofKey("gclog").orElseThrow());
        assertEquals(IntroPage.THREADDUMP, IntroPage.ofKey("threaddump").orElseThrow());
        assertEquals(IntroPage.SOSREPORT, IntroPage.ofKey("sosreport").orElseThrow());
        for (String bad : new String[]{ null, "", "CORE", "heap", "core " }) {
            assertTrue(IntroPage.ofKey(bad).isEmpty(), "거부해야 할 키: " + bad);
        }
    }

    // ── 화면 ────────────────────────────────────────────

    @ParameterizedTest
    @EnumSource(IntroPage.class)
    @DisplayName("표시 여부가 body 속성으로 내려가고, 모델에 값이 없으면 띄우지 않는다")
    void bodyAttributeFollowsModel(IntroPage page) {
        assertTrue(render(page, true).contains("<body data-page-intro=\"show\">"));
        assertTrue(render(page, false).contains("<body data-page-intro=\"hidden\">"));
        assertTrue(render(page, null).contains("<body data-page-intro=\"hidden\">"));
    }

    @ParameterizedTest
    @EnumSource(IntroPage.class)
    @DisplayName("도움말 버튼은 상단바 제목 바로 뒤에 있고, 모달은 화면 키 + 4장 + 체크 + 확인을 가진다")
    void helpButtonAndModalMarkup(IntroPage page) throws IOException {
        String html = render(page, true);
        String dump = System.getProperty("pageintro.render.dump");
        if (dump != null && !dump.isBlank()) {
            Files.writeString(Path.of(dump, page.key() + ".html"), html, StandardCharsets.UTF_8);
        }
        assertTrue(html.trim().endsWith("</html>"), "문서 끝까지 렌더되지 않았다");

        int title = html.indexOf("<span class=\"topbar-title\">" + topbarTitle(page) + "</span>");
        int help = html.indexOf("id=\"pageIntroHelpBtn\"");
        int steps = html.indexOf("<nav class=\"cd-steps\"");
        assertTrue(title >= 0 && title < help && help < steps, "제목 → 도움말 버튼 → 단계 표시 순서");
        assertEquals(1, count(html, "id=\"pageIntroHelpBtn\""), "도움말 버튼은 하나");
        assertTrue(html.contains("aria-label=\"화면 소개 다시 보기\"") && html.contains("<span class=\"pi-help-txt\">화면 소개</span>"),
                "좁은 화면에서 글자를 숨겨도 이름이 남고, 보이는 글자가 이름에 들어 있다");

        assertEquals(page == IntroPage.CORE ? 0 : 1, count(html, "class=\"cd-topbar pi-tight\""),
                "휴대폰에서 단계 점을 숨기는 화면은 코어 덤프를 뺀 셋");
        assertEquals(1, count(html, "id=\"pageIntroModal\""), "모달은 하나");
        assertTrue(html.contains("class=\"modal-ov pi-modal\""), "공용 모달 클래스");
        assertEquals(1, count(html, "data-intro-page=\"" + page.key() + "\""), "화면 키");
        assertEquals(4, count(html, "<section class=\"pi-slide"), "장 수");
        assertEquals(1, count(html, "<section class=\"pi-slide is-on\""), "처음 보이는 장은 하나");
        assertEquals(4, count(html, "<button type=\"button\" class=\"pi-dot"), "점 수 = 장 수");
        assertTrue(html.contains("id=\"piHide\""), "더 이상 보지 않기");
        assertTrue(html.contains("id=\"piOk\" hidden"), "확인은 마지막 장에서만 보인다");
        assertTrue(html.contains("/css/page-intro.css"), "스타일 로드");
        assertTrue(html.contains("/js/page-intro.js"), "스크립트 로드");

        // 모달 안에는 인라인 핸들러를 두지 않는다 (함정 112)
        int from = html.indexOf("id=\"pageIntroModal\"");
        String modal = html.substring(from, html.indexOf("class=\"pi-foot\"", from));
        assertFalse(modal.contains("onclick="), "소개 모달에 인라인 onclick 이 있다");
        assertFalse(modal.contains("th:"), "풀리지 않은 Thymeleaf 속성이 남았다");
    }

    @Test
    @DisplayName("스크립트는 계정 API 로 저장하고 브라우저 저장소를 쓰지 않으며, 연출 클래스가 CSS 에 있다")
    void scriptAndCssContract() throws IOException {
        String js = Files.readString(Path.of("src/main/resources/static/js/page-intro.js"), StandardCharsets.UTF_8);
        assertTrue(js.contains("'/api/account/intro'"), "저장 API");
        assertTrue(js.contains("page: pageKey"), "화면 키를 함께 보낸다");
        assertTrue(js.contains("Common.fetchJSON"), "CSRF 는 Common.fetchJSON 이 붙인다");
        // 주석을 뺀 코드에 브라우저 저장소가 없어야 한다 — 계정 단위가 아니다
        String code = js.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)//.*$", "");
        assertFalse(code.contains("localStorage") || code.contains("sessionStorage"), "브라우저 저장소 사용");
        assertTrue(code.contains("Common.logError"), "저장 실패를 삼키지 않는다");

        String css = Files.readString(Path.of("src/main/resources/static/css/page-intro.css"), StandardCharsets.UTF_8);
        for (String k : new String[]{ ".pi-help-btn", ".pi-modal.open", ".pi-modal.closing", "@keyframes piBoxIn",
                "@keyframes piBoxOut", ".pi-slide.from-r", ".pi-slide.from-l", "@keyframes piSlideR",
                "@keyframes piIn1", "@keyframes piFill", "@keyframes piShake", "@keyframes piDraw" }) {
            assertTrue(css.contains(k), "CSS 에 없다: " + k);
        }
        String reduce = css.substring(css.lastIndexOf("@media (prefers-reduced-motion: reduce)"));
        assertTrue(reduce.contains(".pi-slide.is-on .pi-a1") && reduce.contains(".pi-modal.open")
                && reduce.contains("animation: none"), "움직임 줄이기에서 연출을 끈다");

        // 휴대폰 — 그림을 통째로 줄이지 않고(글자가 6px 가 됐다) 다시 배치하며, 밀어서 넘긴다
        assertFalse(css.replaceAll("(?s)/\\*.*?\\*/", "").contains("zoom:"), "그림을 zoom 으로 줄이지 않는다");
        assertTrue(css.contains("@media (max-width: 640px), (max-height: 480px)"), "세로·가로 휴대폰 공통 배치");
        assertTrue(css.contains("@keyframes piSheetIn") && css.indexOf("@keyframes piSheetIn")
                < css.lastIndexOf("@media (prefers-reduced-motion: reduce)"), "움직임 줄이기 규칙이 시트 연출보다 뒤에 있어야 이긴다");
        assertTrue(code.contains("'touchstart'") && code.contains("'touchend'"), "좌우로 밀어 넘기기");
        assertEquals(1, count(code, "classList.add('pi-lock')"));
        assertEquals(1, count(code, "classList.remove('pi-lock')"), "닫으면 뒤 화면 스크롤을 푼다");

        // 조각이 쓰는 클래스는 모두 CSS 에 있다 (오타·옮기다 빠뜨린 규칙 방지)
        String frag = Files.readString(Path.of("src/main/resources/templates/fragments/page-intro.html"), StandardCharsets.UTF_8);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("class=\"([^\"]+)\"").matcher(frag);
        while (m.find()) {
            for (String c : m.group(1).trim().split("\\s+")) {
                if (c.startsWith("pi-")) assertTrue(css.contains("." + c), "조각이 쓰는 클래스가 CSS 에 없다: " + c);
            }
        }
    }
}
