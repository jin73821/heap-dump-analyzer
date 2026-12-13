package com.heapdump.analyzer.config;

import com.heapdump.analyzer.service.CustomUserDetailsService;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.DefaultCsrfToken;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.security.web.csrf.XorCsrfTokenRequestAttributeHandler;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;

/**
 * 보안 조치 S2-005 (2026-12-13) — 로그인 실패 응답으로 잠긴·비활성 계정을 비밀번호 없이 알아내지 못한다.
 *
 * <p>실제 {@link SecurityConfig} 필터 체인 + 실제 인증 제공자(bcrypt)로 {@code POST /login} 을 보낸다.
 * 종전엔 잠김·비활성 검사가 비밀번호 비교 앞이라, 아무 비밀번호나 넣어도 {@code error=locked}·{@code error=disabled} 로 갈렸다.
 * 사용자 결정: 비밀번호가 맞았을 때만 잠김·비활성을 알린다.
 */
@SpringJUnitWebConfig(LoginStatusDisclosureTest.TestConfig.class)
class LoginStatusDisclosureTest {

    private static final String PW = "Right#Pass1";
    private static final String HASH = new BCryptPasswordEncoder(4).encode(PW);
    private static final String RAW_TOKEN = "11111111-2222-3333-4444-555555555555";

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @Import({SecurityConfig.class, com.heapdump.analyzer.service.EndedSessionRegistry.class})
    static class TestConfig {
        @Bean
        CustomUserDetailsService customUserDetailsService() {
            CustomUserDetailsService uds = Mockito.mock(CustomUserDetailsService.class);
            Mockito.when(uds.loadUserByUsername(Mockito.anyString())).thenAnswer(inv -> {
                String name = inv.getArgument(0);
                return switch (name) {
                    case "normal" -> User.withUsername(name).password(HASH).roles("USER").build();
                    case "locked" -> User.withUsername(name).password(HASH).roles("USER").accountLocked(true).build();
                    case "disabled" -> User.withUsername(name).password(HASH).roles("USER").disabled(true).build();
                    default -> throw new UsernameNotFoundException(name);
                };
            });
            return uds;
        }

        @Bean
        TwoFactorAuthenticationSuccessHandler twoFactorAuthenticationSuccessHandler() {
            return Mockito.mock(TwoFactorAuthenticationSuccessHandler.class);
        }
    }

    @Autowired WebApplicationContext wac;
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        Filter chain = wac.getBean("springSecurityFilterChain", Filter.class);
        mvc = MockMvcBuilders.webAppContextSetup(wac).addFilters(chain).build();
    }

    private static MockHttpSession anonymousSessionWithToken() {
        MockHttpSession s = new MockHttpSession();
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setSession(s);
        new HttpSessionCsrfTokenRepository().saveToken(
                new DefaultCsrfToken("X-CSRF-TOKEN", "_csrf", RAW_TOKEN), r, new MockHttpServletResponse());
        return s;
    }

    private static String maskedToken() {
        MockHttpServletRequest r = new MockHttpServletRequest();
        new XorCsrfTokenRequestAttributeHandler().handle(r, new MockHttpServletResponse(),
                () -> new DefaultCsrfToken("X-CSRF-TOKEN", "_csrf", RAW_TOKEN));
        return ((CsrfToken) r.getAttribute(CsrfToken.class.getName())).getToken();
    }

    private void expectLogin(String user, String password, String expectedUrl) throws Exception {
        mvc.perform(post("/login").session(anonymousSessionWithToken())
                        .param("username", user).param("password", password).param("_csrf", maskedToken()))
                .andExpect(redirectedUrl(expectedUrl));
    }

    /**
     * 잠긴 계정의 틀린 비밀번호가 error=true 인 것은 전역 AuthenticationManager 에 기본 제공자(잠김 검사가 앞)가 따로 생기지 않았다는
     * 증거이기도 하다 — 생기면 지역 실패 뒤 전역이 다시 검사해 error=locked 가 된다(SecurityConfig.daoAuthenticationProvider 주석).
     */
    @Test
    @DisplayName("틀린 비밀번호는 없는 계정·정상·잠김·비활성 모두 같은 error=true")
    void wrongPasswordLooksTheSameForEveryAccount() throws Exception {
        expectLogin("nobody", "Wrong#Pass1", "/login?error=true");
        expectLogin("normal", "Wrong#Pass1", "/login?error=true");
        expectLogin("locked", "Wrong#Pass1", "/login?error=true");
        expectLogin("disabled", "Wrong#Pass1", "/login?error=true");
    }

    @Test
    @DisplayName("비밀번호가 맞으면 잠김·비활성을 알린다")
    void rightPasswordRevealsStatus() throws Exception {
        expectLogin("locked", PW, "/login?error=locked");
        expectLogin("disabled", PW, "/login?error=disabled");
    }
}
