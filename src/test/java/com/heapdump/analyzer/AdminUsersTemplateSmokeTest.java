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
 * admin/users.html 렌더 스모크 — 설정 탭의 Account Lockout Policy 카드 (2026-09-13).
 *
 * <p>방어 대상 ①: 함정 23 — {@code th:inline} 없는 {@code <script>} 안의 {@code [[} 도
 * Thymeleaf 3 는 인라인 표현식으로 해석해 파싱이 깨지고, 응답이 이미 chunked 로 나가던 중이면
 * 브라우저에는 빈 화면({@code ERR_INCOMPLETE_CHUNKED_ENCODING})만 뜬다.
 *
 * <p>방어 대상 ②: 잠금 정책의 초기값은 컨트롤러 모델을 <b>서버 렌더</b>한 {@code data-*} 속성에서
 * 읽는다 (JS 가 별도 GET 을 하지 않는다). 이 배선이 끊기면 화면은 멀쩡한데 토글이 늘 기본값으로
 * 보이고, 관리자가 그 상태로 저장하면 정책이 조용히 되돌아간다.
 */
class AdminUsersTemplateSmokeTest {

    /** {@code ${_csrf.token}} / {@code ${_csrf.headerName}} 해석용 최소 스텁. */
    public static final class CsrfStub {
        public String getToken()         { return "test-token"; }
        public String getHeaderName()    { return "X-CSRF-TOKEN"; }
        public String getParameterName() { return "_csrf"; }
    }

    private static String render(Map<String, Object> model) {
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
        model.forEach(ctx::setVariable);
        return engine.process("admin/users", ctx);
    }

    /** AdminController.usersPage() 가 넣는 모델과 같은 키 구성 */
    private static Map<String, Object> model(boolean lockEnabled, int threshold, boolean adminExempt) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("_csrf", new CsrfStub());
        m.put("twoFactorMode", "off");
        m.put("twoFactorAdminPolicy", "enforce_no_lock");
        m.put("ssoEndpointUrl", "");
        m.put("ssoClientId", "");
        m.put("ssoRedirectUri", "");
        m.put("ssoClientSecretSet", false);
        m.put("passwordExpiryDays", 0);
        m.put("passwordExpiryAdminExempt", true);
        m.put("accountLockoutEnabled", lockEnabled);
        m.put("accountLockoutThreshold", threshold);
        m.put("accountLockoutAdminExempt", adminExempt);
        m.put("concurrentLoginLimit", false);
        m.put("proxyIpEnabled", false);
        m.put("proxyIpAddresses", "");
        m.put("clientIpRemote", "192.168.56.4");
        m.put("clientIpForwarded", "없음");
        m.put("clientIpResolved", "192.168.56.4");
        return m;
    }

    @Test
    @DisplayName("Client IP 카드 — 프록시 IP 사용 토글·목록·지금 이 요청 표시가 서버 렌더된다 (v2.7.13)")
    void clientIpCardRenders() {
        Map<String, Object> m = model(false, 10, true);
        m.put("proxyIpEnabled", true);
        m.put("proxyIpAddresses", "10.1.2.3, 10.1.2.0/24");
        m.put("clientIpRemote", "10.1.2.3");
        m.put("clientIpForwarded", "X-Forwarded-For: 172.16.0.5");
        m.put("clientIpResolved", "172.16.0.5");
        String html = render(m);

        assertTrue(html.contains("id=\"proxyIpCard\""), "Client IP 카드가 없다");
        assertTrue(html.contains("data-enabled=\"true\" data-addresses=\"10.1.2.3, 10.1.2.0/24\""), "초기 상태가 data-* 로 내려가지 않는다");
        java.util.regex.Matcher tog = java.util.regex.Pattern.compile("<input[^>]*id=\"proxyIpEnabled\"[^>]*>").matcher(html);
        assertTrue(tog.find(), "프록시 IP 사용 토글이 없다");
        assertTrue(tog.group().contains("checked"), "켜짐 상태 토글이 서버 렌더되지 않았다: " + tog.group());
        assertTrue(html.contains("value=\"10.1.2.3, 10.1.2.0/24\""), "프록시 목록 입력값이 없다");
        assertTrue(html.contains("<b id=\"proxyIpCurrent\">172.16.0.5</b>"), "기록되는 IP 표시가 없다");
        assertTrue(html.contains("X-Forwarded-For: 172.16.0.5"), "프록시 헤더 요약이 없다");
        assertTrue(html.contains("/api/settings/client-ip"), "저장 엔드포인트 호출부가 없다");
        assertTrue(html.trim().endsWith("</html>"), "문서 끝까지 렌더되지 않았다");
    }

    @Test
    @DisplayName("Concurrent Login 카드 — 동시 로그인 제한 토글과 초기 상태가 서버 렌더된다 (2026-12-14)")
    void concurrentLoginCardRenders() {
        Map<String, Object> m = model(false, 10, true);
        m.put("concurrentLoginLimit", true);
        String on = render(m);

        java.util.regex.Matcher card = java.util.regex.Pattern
                .compile("<div class=\"card card-full\" id=\"concurrentLoginCard\"[^>]*>").matcher(on);
        assertTrue(card.find(), "동시 로그인 제한 카드가 없다");
        assertTrue(card.group().contains("data-enabled=\"true\""), "초기 상태가 data-* 로 내려가지 않는다: " + card.group());
        java.util.regex.Matcher tog = java.util.regex.Pattern.compile("<input[^>]*id=\"concurrentLoginEnabled\"[^>]*>").matcher(on);
        assertTrue(tog.find(), "동시 로그인 제한 토글이 없다");
        assertTrue(tog.group().contains("checked"), "켜짐 상태 토글이 서버 렌더되지 않았다: " + tog.group());
        assertTrue(on.contains("id=\"concurrentLoginStatus\""), "상태 안내 자리가 없다");
        assertTrue(on.contains("/api/settings/concurrent-login?enabled="), "저장 엔드포인트 호출부가 없다");
        // 잠금 정책 카드와 Client IP 카드 사이에 둔다
        assertTrue(on.indexOf("id=\"lockPolicyCard\"") < on.indexOf("id=\"concurrentLoginCard\"")
                && on.indexOf("id=\"concurrentLoginCard\"") < on.indexOf("id=\"proxyIpCard\""), "카드 순서가 다르다");

        String off = render(model(false, 10, true));
        java.util.regex.Matcher offTog = java.util.regex.Pattern.compile("<input[^>]*id=\"concurrentLoginEnabled\"[^>]*>").matcher(off);
        assertTrue(offTog.find());
        assertFalse(offTog.group().contains("checked"), "꺼짐인데 토글이 켜져 렌더됐다: " + offTog.group());
        assertTrue(off.trim().endsWith("</html>"), "문서 끝까지 렌더되지 않았다");
    }

    @Test
    @DisplayName("admin/users.html 이 끝까지 파싱/렌더되고 Account Lockout Policy 카드가 존재한다")
    void adminUsersRenders() {
        String html = render(model(false, 10, true));

        assertTrue(html.contains("Account Lockout Policy"), "잠금 정책 카드가 렌더되지 않았다");
        assertTrue(html.contains("id=\"lockEnabled\""), "기능 사용 토글이 없다");
        assertTrue(html.contains("id=\"lockThreshold\""), "임계 횟수 입력이 없다");
        assertTrue(html.contains("id=\"lockAdminExempt\""), "관리자 예외 토글이 없다");
        assertTrue(html.contains("/api/settings/account-lockout"), "저장 엔드포인트 호출부가 없다");
        // 파싱이 중간에 끊기면 여기까지 오지 못한다 (함정 23).
        assertTrue(html.trim().endsWith("</html>"), "문서 끝까지 렌더되지 않았다 (파싱 중단 의심)");
        assertFalse(html.contains("th:replace"), "미처리 th:replace 가 남았다");
        assertFalse(html.contains("[["), "인라인 표현식으로 해석될 '[[' 가 남아 있다");
    }

    @Test
    @DisplayName("잠금 정책 초기값은 서버 렌더 data-* 로 내려간다 (JS 가 GET 으로 다시 묻지 않는다)")
    void lockPolicyInitialStateIsServerRendered() {
        String on = render(model(true, 5, false));
        assertTrue(on.contains("data-enabled=\"true\""), "활성 상태가 서버 렌더되지 않았다");
        assertTrue(on.contains("data-threshold=\"5\""), "임계 횟수가 서버 렌더되지 않았다");
        assertTrue(on.contains("data-exempt=\"false\""), "관리자 예외가 서버 렌더되지 않았다");

        String off = render(model(false, 10, true));
        assertTrue(off.contains("data-enabled=\"false\""));
        assertTrue(off.contains("data-threshold=\"10\""));
        assertTrue(off.contains("data-exempt=\"true\""));
    }

    @Test
    @DisplayName("사용자 목록: 최근 접속 열 + 조밀 표·작업 버튼 스타일이 사용자 탭에만 갇혀 있다 (2026-09-14)")
    void userListDensityAndActions() {
        String html = render(model(false, 10, true));

        assertTrue(html.contains(">최근 접속</th>"), "최근 접속 열 헤더가 없다");
        assertTrue(html.contains("<th class=\"u-act-h\">작업</th>"), "작업 열이 오른쪽 정렬 헤더가 아니다");
        assertTrue(html.contains("<tbody id=\"userBody\">"), "이벤트 위임 대상 tbody id 가 없다");
        assertTrue(html.contains("<td colspan=\"8\" class=\"lh-empty\">"), "열이 8개인데 빈 행 colspan 이 맞지 않다");
        assertFalse(html.contains("colspan=\"7\" class=\"lh-empty\">'"), "옛 7열 colspan 이 JS 에 남아 있다");

        // 조밀 표 규칙은 #panel-users·#panel-active 로 가둔다 — 다른 탭(접속 이력/계정 신청) 표를 건드리면 안 된다
        assertTrue(html.contains("#panel-users .utable td, #panel-active .utable td { padding: 5px 10px;"),
                "조밀 표 규칙이 사용자·현재 접속 탭 범위가 아니다");
        // 버튼 폰트 상속 누락이 종전 결함(라벨 Arial) — 되돌아가면 안 된다
        int ubtn = html.indexOf(".ubtn { display: inline-flex;");
        assertTrue(ubtn > 0 && html.indexOf("font-family: inherit;", ubtn) - ubtn < 400, "작업 버튼이 폰트를 상속하지 않는다");
        // 메뉴는 표 스크롤 컨테이너에 잘리지 않도록 fixed
        assertTrue(html.contains(".u-menu { position: fixed;"), "더보기 메뉴가 fixed 가 아니다 (overflow-x 컨테이너에 잘린다)");
        // 위험·드문 동작은 메뉴로, 기본 관리자 삭제는 메뉴에서 비활성
        assertTrue(html.contains("data-act=\"delete\"") && html.contains("보호 계정"), "삭제 메뉴 항목/보호 계정 안내가 없다");
        assertTrue(html.contains("aria-haspopup=\"menu\""), "더보기 버튼 접근성 속성이 없다");
        assertTrue(html.contains("function renderLastLogin(u)") && html.contains("기록 없음"), "최근 접속 렌더러가 없다");
    }

    @Test
    @DisplayName("현재 접속: 다중 선택 계약 id + 브라우저는 만료 예정 오른쪽 + 잘린 칸만 툴팁 (2026-11-03)")
    void activeSessionsSelectionAndBrowserColumn() {
        String html = render(model(false, 10, true));

        // select-mode.js 고정 id 가 하나라도 빠지면 첫 클릭에서 죽는다 (함정 65)
        for (String id : new String[]{"selectModeBtn", "selectModeBtnLabel", "selectActionBar", "saCount", "saDelBtn", "allCheck"}) {
            assertTrue(html.contains("id=\"" + id + "\""), "select-mode 고정 id 누락: " + id);
        }
        int select = html.indexOf("/js/select-mode.js");
        assertTrue(select > 0 && select < html.indexOf("SelectMode.create"), "select-mode.js 는 페이지 JS 앞에 실어야 한다");
        assertTrue(html.contains("/js/float-tooltip.js"), "data-tooltip 을 쓰는데 float-tooltip.js 로드가 없다");

        // 열 순서: 만료 예정 → 브라우저 → 작업, 체크 열까지 10열
        int expires = html.indexOf("<th>만료 예정</th>");
        int browser = html.indexOf("<th class=\"as-ua-h\">브라우저</th>");
        int action = html.indexOf("<th class=\"u-act-h\">작업</th>", expires);
        assertTrue(expires > 0 && expires < browser && browser < action, "브라우저 열이 만료 예정과 작업 사이가 아니다");
        assertTrue(html.contains("<td colspan=\"10\" class=\"lh-empty lh-loading\"><span class=\"tb-loading-wrap\" role=\"status\"><span class=\"tb-spinner\""),
                "현재 접속 로딩 행 colspan 이 10열이 아니다");

        // 본인 행은 체크박스가 없어야 한다 — 전체 선택은 disabled 를 보지 않고 모든 .row-check 를 켠다
        assertTrue(html.contains("var check = it.isCurrent ? '' :"), "본인 세션이 선택 대상에 들어간다");
        // 자동 갱신이 행을 다시 그려도 선택이 남는다
        assertTrue(html.contains("(_asSelected[it.sessionId] ? ' checked' : '')"), "재렌더 시 선택 복원이 없다");
        // 탭을 벗어나면 하단 고정 바가 남지 않는다
        assertTrue(html.contains("if (_asMode.active) exitAsSelect();"), "탭 이동 시 선택 모드 종료가 없다");
        assertTrue(html.contains("el.scrollWidth > el.clientWidth"), "잘린 칸만 툴팁을 붙이는 판정이 없다");
    }

    @Test
    @DisplayName("잠금 해제 모달은 사유(OTP/비밀번호)를 표시할 자리를 가진다")
    void unlockModalCarriesReasonSlot() {
        String html = render(model(true, 10, true));
        assertTrue(html.contains("id=\"ulReason\""), "잠금 사유 표시 자리가 없다");
        assertFalse(html.contains("잠금(OTP 반복 실패)을 해제"),
                "사유가 OTP 로 고정된 옛 문구가 남아 있다 (비밀번호 잠금에 거짓 안내)");
    }

    @Test
    @DisplayName("탭마다 표를 불러오는 동안 스피너 — 첫 화면·탭 전환·새로고침은 스피너, 현재 접속 10초 자동 갱신은 조용히 (2026-11-27)")
    void tablesShowSpinnerWhileLoading() {
        String html = render(model(false, 10, true));

        // 첫 렌더의 자리표시 행 — 탭마다 열 수에 맞는 colspan 의 스피너
        String[][] tabs = { {"userBody", "8"}, {"asBody", "10"}, {"reqBody", "9"}, {"lhBody", "6"} };
        for (String[] t : tabs) {
            int at = html.indexOf("<tbody id=\"" + t[0] + "\">");
            assertTrue(at > 0, t[0] + " 가 없다");
            String first = html.substring(at, html.indexOf("</tr>", at));
            assertTrue(first.contains("<tr class=\"tb-loading-row\"><td colspan=\"" + t[1] + "\" class=\"lh-empty lh-loading\">")
                    && first.contains("<span class=\"tb-spinner\" aria-hidden=\"true\"></span>"), t[0] + " 첫 행이 스피너가 아니다");
        }
        assertFalse(html.contains("데이터를 불러오는 중..."), "스피너 없는 옛 로딩 문구가 남아 있다");

        // 다시 불러올 때도 스피너 — 네 적재 함수가 모두 같은 헬퍼를 거친다
        assertTrue(html.contains("function showTableLoading(body, cols, text) {"), "로딩 헬퍼가 없다");
        assertTrue(html.contains("showTableLoading(body, 8, '사용자 목록을 불러오는 중…');"), "사용자 목록 로딩 스피너");
        assertTrue(html.contains("showTableLoading(body, 9, '계정 신청을 불러오는 중…');"), "계정 신청 로딩 스피너");
        assertTrue(html.contains("showTableLoading(body, 6, '접속 이력을 불러오는 중…');"), "접속 이력 로딩 스피너");
        assertTrue(html.contains("if (!(opts && opts.silent)) showTableLoading(body, 10, '접속 중인 세션을 불러오는 중…');"), "현재 접속 로딩 스피너");

        // 자동 갱신은 조용히 — 10초마다 표가 스피너로 바뀌면 읽던 행이 사라진다
        assertTrue(html.contains("var tick = function() { loadActive({ silent: true }); };"), "자동 갱신이 스피너를 띄운다");
        assertTrue(html.contains("managedInterval(tick, 10000)"), "자동 갱신이 조용한 경로를 쓰지 않는다");
        assertFalse(html.contains("managedInterval(loadActive, 10000)"), "자동 갱신이 스피너 경로(loadActive())를 직접 부른다");

        // 사용자·현재 접속 탭은 id 선택자가 칸 여백을 5px 로 덮는다 — 로딩 행 여백은 같은 명시도로 되돌린다
        assertTrue(html.contains("#panel-users .utable td.lh-loading, #panel-active .utable td.lh-loading,"), "로딩 행 여백이 덮인다");
        assertTrue(html.contains("@keyframes tb-spin"), "스피너 회전 애니메이션이 없다");
    }
}
