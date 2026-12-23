package com.heapdump.analyzer.service;

import com.heapdump.analyzer.config.TwoFactorAuthenticationSuccessHandler;
import com.heapdump.analyzer.model.entity.User;
import com.heapdump.analyzer.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/**
 * 부분 인증에서 완전 인증으로 올라갈 때 세션 ID 를 바꾼다 (2026-12-19, 보안 조치 S2-006 — AUTH_SECURITY.md 함정 120).
 *
 * <p>1차(비밀번호) 로그인 때는 Spring Security 가 ID 를 바꾸지만, OTP 통과와 강제 비밀번호 변경 뒤 승격은 서비스가 직접
 * SecurityContext 를 바꾸므로 종전엔 ID 가 그대로였다. 고정하는 것: ① 두 승격 모두 ID 가 바뀐다 ② 로그인 기록은 새 ID 로
 * 남거나 옮겨진다(활성 세션 화면의 IP·브라우저 매칭) ③ 세션 속성(SecurityContext)은 새 ID 에서도 그대로다
 * ④ 승격을 거부하면 바꾸지 않는다.
 */
class SessionIdRotationTest {

    private final UserRepository users = Mockito.mock(UserRepository.class);
    private final CustomUserDetailsService uds = Mockito.mock(CustomUserDetailsService.class);
    private final LoginHistoryRecorder history = Mockito.mock(LoginHistoryRecorder.class);
    private final PasswordPolicyConfigService policy = Mockito.mock(PasswordPolicyConfigService.class);
    private final ConcurrentLoginGuard guard = Mockito.mock(ConcurrentLoginGuard.class);
    private final TwoFactorService svc = new TwoFactorService(users, uds, history,
            Mockito.mock(TwoFactorConfigService.class), policy, guard);

    private final MockHttpServletRequest req = new MockHttpServletRequest();
    private final MockHttpServletResponse res = new MockHttpServletResponse();
    private MockHttpSession session;

    @BeforeEach
    void setUp() {
        session = new MockHttpSession(null, "pre-auth-id");
        session.setAttribute("keep", "value");
        req.setSession(session);
        req.setRequestedSessionId("pre-auth-id");
        Mockito.when(uds.loadUserByUsername("alice")).thenReturn(
                org.springframework.security.core.userdetails.User.withUsername("alice").password("x").roles("USER").build());
        Mockito.when(users.findByUsername("alice")).thenReturn(Optional.of(new User()));
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private static void authenticateAs(String role) {
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                "alice", null, List.of(new SimpleGrantedAuthority(role))));
    }

    @Test
    @DisplayName("OTP 통과 → 완전 인증: ID 가 바뀌고, 로그인 성공은 새 ID 로 기록되며, 속성은 그대로다")
    void otpCompletionRotates() {
        authenticateAs(TwoFactorAuthenticationSuccessHandler.ROLE_PRE_AUTH);
        Mockito.when(policy.mustChangeAtLogin(any())).thenReturn(false);
        AtomicReference<String> recordedId = new AtomicReference<>();
        Mockito.doAnswer(inv -> { recordedId.set(req.getSession(false).getId()); return null; })
                .when(history).recordSuccess(eq("alice"), any());

        assertEquals(TwoFactorService.LoginCompletion.COMPLETE, svc.completeAuthentication(req, res));

        String newId = req.getSession(false).getId();
        assertNotEquals("pre-auth-id", newId, "OTP 통과 뒤에도 1차 단계의 세션 ID 가 그대로다");
        assertEquals(newId, recordedId.get(), "로그인 기록이 새 ID 를 가리켜야 활성 세션 화면이 IP 를 찾는다");
        assertSame(session, req.getSession(false), "세션 객체(속성)는 그대로 — ID 만 바뀐다");
        assertEquals("value", session.getAttribute("keep"));
        assertNotNull(session.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY),
                "완전 인증이 새 ID 의 세션에 저장돼야 한다");
        Mockito.verify(guard).onLoginCompleted("alice", req);
    }

    @Test
    @DisplayName("OTP 통과 → 강제 비밀번호 변경 대기: 여기서도 ID 를 바꾼다")
    void otpThenForcedChangeRotates() {
        authenticateAs(TwoFactorAuthenticationSuccessHandler.ROLE_PRE_AUTH);
        Mockito.when(policy.mustChangeAtLogin(any())).thenReturn(true);
        assertEquals(TwoFactorService.LoginCompletion.PWD_EXPIRED, svc.completeAuthentication(req, res));
        assertNotEquals("pre-auth-id", req.getSession(false).getId());
    }

    @Test
    @DisplayName("강제 변경 뒤 승격: ID 가 바뀌고 로그인 기록을 옛 ID → 새 ID 로 옮긴다")
    void upgradeAfterChangeRotatesAndMovesHistory() {
        authenticateAs(PasswordPolicyConfigService.ROLE_PWD_EXPIRED);
        assertTrue(svc.upgradeAfterPasswordChange(req, res));
        String newId = req.getSession(false).getId();
        assertNotEquals("pre-auth-id", newId);
        Mockito.verify(history).moveSessionId("pre-auth-id", newId);
        Mockito.verify(guard).onLoginCompleted("alice", req);
    }

    @Test
    @DisplayName("승격 거부(비활성 계정) — ID 를 바꾸지 않고 기록도 남기지 않는다")
    void refusedPromotionDoesNotRotate() {
        authenticateAs(TwoFactorAuthenticationSuccessHandler.ROLE_PRE_AUTH);
        Mockito.when(uds.loadUserByUsername("alice")).thenReturn(
                org.springframework.security.core.userdetails.User.withUsername("alice").password("x").roles("USER").disabled(true).build());
        assertEquals(TwoFactorService.LoginCompletion.FAILED, svc.completeAuthentication(req, res));
        assertEquals("pre-auth-id", req.getSession(false).getId());
        Mockito.verify(history, Mockito.never()).recordSuccess(anyString(), any());
        authenticateAs(PasswordPolicyConfigService.ROLE_PWD_EXPIRED);
        assertFalse(svc.upgradeAfterPasswordChange(req, res));
        assertEquals("pre-auth-id", req.getSession(false).getId());
        Mockito.verify(history, Mockito.never()).moveSessionId(anyString(), anyString());
    }

    @Test
    @DisplayName("세션이 없어도(이례적) 승격은 예외 없이 끝난다")
    void noSessionIsHarmless() {
        MockHttpServletRequest bare = new MockHttpServletRequest();
        authenticateAs(PasswordPolicyConfigService.ROLE_PWD_EXPIRED);
        assertTrue(svc.upgradeAfterPasswordChange(bare, res));
        Mockito.verify(history, Mockito.never()).moveSessionId(anyString(), anyString());
    }

    @Test
    @DisplayName("S5-016: 두 승격 모두 세션에 저장한 인증 객체에 비밀번호 해시가 없다")
    void promotedPrincipalHasNoPasswordHash() {
        String hash = "$2a$10$hash-must-not-be-stored";
        Mockito.when(uds.loadUserByUsername("alice")).thenAnswer(i ->
                org.springframework.security.core.userdetails.User.withUsername("alice").password(hash).roles("USER").build());
        authenticateAs(TwoFactorAuthenticationSuccessHandler.ROLE_PRE_AUTH);
        assertEquals(TwoFactorService.LoginCompletion.COMPLETE, svc.completeAuthentication(req, res));
        assertNoHashInSession(hash);

        authenticateAs(PasswordPolicyConfigService.ROLE_PWD_EXPIRED);
        assertTrue(svc.upgradeAfterPasswordChange(req, res));
        assertNoHashInSession(hash);
    }

    /** Spring Session JDBC 와 같은 Java 직렬화 결과에서 찾는다. */
    private void assertNoHashInSession(String hash) {
        Object ctx = session.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
        String bytes = new String(org.springframework.util.SerializationUtils.serialize(ctx),
                java.nio.charset.StandardCharsets.ISO_8859_1);
        assertTrue(bytes.contains("alice"));
        assertFalse(bytes.contains(hash), "세션에 저장되는 인증 객체에 비밀번호 해시가 남아 있다");
    }
}
