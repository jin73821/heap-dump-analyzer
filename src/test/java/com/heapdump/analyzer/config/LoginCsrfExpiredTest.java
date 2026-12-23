package com.heapdump.analyzer.config;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.heapdump.analyzer.controller.AuthController;
import com.heapdump.analyzer.service.TwoFactorConfigService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.csrf.DefaultCsrfToken;
import org.springframework.security.web.csrf.InvalidCsrfTokenException;
import org.springframework.security.web.csrf.MissingCsrfTokenException;
import org.springframework.ui.ExtendedModelMap;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 로그인 화면을 오래 열어 두고 제출하면 Whitelabel 403 이 나오던 문제 (2026-12-10, 함정 99).
 *
 * <p>세션(3h)이 끝나 세션에 있던 CSRF 토큰이 사라지면 {@code POST /login} 이 CsrfFilter 에서 거부된다. 종전 처리기는 화면 요청을
 * {@code sendError(403)} 로 끝내 오류 템플릿이 없는 Boot 기본 Whitelabel 화면이 나왔고 애플리케이션 로그에도 남지 않았다
 * (운영 접근 로그: 10:22 GET /login → 16:03 POST /login 403 275바이트, 로컬 재현 동일).
 *
 * <p>고정하는 것: ① 화면 요청의 CSRF 실패(소실·불일치) → {@code /login?error=expired} + 로그 한 줄 ② 로그인 화면 문구
 * ③ 종전 분기 유지 — {@code /api/**} 401 JSON, 세션이 살아 있는 OTP 단계는 OTP 화면, CSRF 가 아닌 거부는 403.
 */
class LoginCsrfExpiredTest {

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger securityLogger = (Logger) LoggerFactory.getLogger(SecurityConfig.class);

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        securityLogger.detachAppender(logs);
    }

    private static MockHttpServletRequest post(String uri) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", uri);
        req.setRemoteAddr("112.218.186.182");
        return req;
    }

    private static InvalidCsrfTokenException invalid() {
        return new InvalidCsrfTokenException(new DefaultCsrfToken("X-CSRF-TOKEN", "_csrf", "server"), "stale");
    }

    @Test
    @DisplayName("오래 열어 둔 로그인 화면 제출(세션 만료 → 토큰 소실) → /login?error=expired + 로그")
    void staleLoginPageRedirectsAndLogs() throws IOException {
        logs.start();
        securityLogger.addAppender(logs);
        MockHttpServletRequest req = post("/login");
        req.setRequestedSessionId("expired-session-id");   // 브라우저는 옛 세션 쿠키를 보내지만 저장소엔 없다
        req.setRequestedSessionIdValid(false);
        MockHttpServletResponse res = new MockHttpServletResponse();

        SecurityConfig.onAccessDenied(req, res, new MissingCsrfTokenException("stale"));

        assertEquals("/login?error=expired", res.getRedirectedUrl());
        assertEquals(302, res.getStatus(), "403 Whitelabel 이 아니라 로그인 화면으로");
        List<ILoggingEvent> lines = logs.list;
        assertEquals(1, lines.size(), "애플리케이션 로그에 한 줄 남아야 한다");
        String msg = lines.get(0).getFormattedMessage();
        assertTrue(msg.startsWith("[Security] action=csrf-denied path=/login method=POST reason=MissingCsrfTokenException")
                && msg.contains("session=expired") && msg.contains("ip=112.218.186.182"), msg);
    }

    @Test
    @DisplayName("토큰 불일치도 같은 처리 — 세션 쿠키 없음은 session=none")
    void invalidTokenToo() throws IOException {
        logs.start();
        securityLogger.addAppender(logs);
        MockHttpServletResponse res = new MockHttpServletResponse();
        SecurityConfig.onAccessDenied(post("/logout"), res, invalid());
        assertEquals("/login?error=expired", res.getRedirectedUrl());
        assertTrue(logs.list.get(0).getFormattedMessage().contains("session=none"), logs.list.get(0).getFormattedMessage());
    }

    @Test
    @DisplayName("로그인 화면 문구 — 자격 증명 오류가 아니라 세션 만료로, 무동작 자동 로그아웃 문구와도 다르다")
    void loginPageMessage() throws IOException {
        AuthController c = new AuthController(Mockito.mock(TwoFactorConfigService.class));
        ExtendedModelMap model = new ExtendedModelMap();
        assertEquals("login", c.loginPage("expired", null, null, null, null, model));
        assertEquals("세션이 만료됐습니다. 다시 입력해 주세요.", model.get("expiredMessage"));
        assertNull(model.get("errorMessage"), "'아이디 또는 비밀번호가 올바르지 않습니다' 로 보이면 안 된다");

        ExtendedModelMap idle = new ExtendedModelMap();
        c.loginPage(null, null, "true", null, null, idle);
        assertTrue(String.valueOf(idle.get("expiredMessage")).startsWith("세션이 만료되어 자동으로 로그아웃"), "?expired(무동작 로그아웃)는 그대로");

        String login = Files.readString(Path.of("src/main/resources/templates/login.html"), StandardCharsets.UTF_8);
        assertTrue(login.contains("th:if=\"${expiredMessage}\"") && login.contains("th:text=\"${expiredMessage}\""), "문구 자리");
    }

    @Test
    @DisplayName("로그인·계정 신청은 보내기 직전에 토큰을 새로 받는다 — 화면이 뜬 뒤 세션 쿠키가 바뀌어도 거부되지 않게(함정 132)")
    void refreshesTokenBeforeSubmit() throws IOException {
        String login = Files.readString(Path.of("src/main/resources/templates/login.html"), StandardCharsets.UTF_8);
        int form = login.indexOf("id=\"loginForm\"");
        assertTrue(form > 0 && login.indexOf("/js/login-csrf.js") > form, "폼 뒤에 실어야 폼을 찾아 붙는다");
        int refresh = login.indexOf("LoginCsrf.refresh(");
        assertTrue(refresh > 0 && refresh < login.indexOf("fetch('/api/account-requests'"), "계정 신청도 갱신 뒤에 보낸다");

        String js = Files.readString(Path.of("src/main/resources/static/js/login-csrf.js"), StandardCharsets.UTF_8);
        assertTrue(js.contains("ev.preventDefault()") && js.contains("refresh(form).then(function () { form.submit(); })"),
                "갱신에 실패해도 제출은 한다");
        assertTrue(js.contains("fetch(form.action") && js.contains("cache: 'no-store'"), "제출할 주소에서 새로 받는다(프록시 경유 포함)");
        assertTrue(js.contains("TIMEOUT_MS"), "응답이 없어도 로그인을 붙잡지 않는다");
    }

    @Test
    @DisplayName("종전 분기 유지 — /api/** 는 401 JSON, 살아 있는 OTP 단계는 OTP 화면, CSRF 아닌 거부는 403")
    void otherBranchesUnchanged() throws IOException {
        MockHttpServletResponse api = new MockHttpServletResponse();
        SecurityConfig.onAccessDenied(post("/api/account/password"), api, new MissingCsrfTokenException("x"));
        assertEquals(401, api.getStatus());
        assertTrue(api.getContentAsString().contains("\"code\":\"SESSION_EXPIRED\""), api.getContentAsString());

        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken("u", null,
                List.of(new SimpleGrantedAuthority(TwoFactorAuthenticationSuccessHandler.ROLE_PRE_AUTH))));
        MockHttpServletResponse otp = new MockHttpServletResponse();
        SecurityConfig.onAccessDenied(post("/login/otp"), otp, invalid());
        assertEquals("/login/otp", otp.getRedirectedUrl(), "세션이 살아 있으면 OTP 화면을 다시 받아 새 토큰으로 제출한다");
        SecurityContextHolder.clearContext();

        MockHttpServletResponse page = new MockHttpServletResponse();
        SecurityConfig.onAccessDenied(post("/admin/users"), page, new AccessDeniedException("role"));
        assertEquals(403, page.getStatus());
        assertNull(page.getRedirectedUrl());
    }
}
