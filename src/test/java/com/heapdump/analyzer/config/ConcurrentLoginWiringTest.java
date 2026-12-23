package com.heapdump.analyzer.config;

import com.heapdump.analyzer.model.entity.User;
import com.heapdump.analyzer.repository.UserRepository;
import com.heapdump.analyzer.service.ConcurrentLoginGuard;
import com.heapdump.analyzer.service.CustomUserDetailsService;
import com.heapdump.analyzer.service.LoginHistoryRecorder;
import com.heapdump.analyzer.service.PasswordPolicyConfigService;
import com.heapdump.analyzer.service.TwoFactorConfigService;
import com.heapdump.analyzer.service.TwoFactorService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/**
 * 동시 로그인 제한이 걸리는 자리 (2026-12-14, S2-006 후속 · AUTH_SECURITY.md 함정 108).
 *
 * <p>완전 인증을 세션에 저장한 네 곳에서만 부른다. OTP 모드의 1차(비밀번호) 성공과 강제 비밀번호 변경 대기 상태에서는 부르지 않는다
 * — 비밀번호만 아는 사람이 OTP 화면까지 와서 정상 사용자를 끊지 못하게.
 */
class ConcurrentLoginWiringTest {

    private final ConcurrentLoginGuard guard = Mockito.mock(ConcurrentLoginGuard.class);

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private static Authentication auth(String role) {
        return UsernamePasswordAuthenticationToken.authenticated("alice", null,
                List.of(new SimpleGrantedAuthority(role)));
    }

    @Nested
    @DisplayName("1차 인증 성공 핸들러")
    class FirstFactor {
        private final TwoFactorConfigService tfa = Mockito.mock(TwoFactorConfigService.class);
        private final TwoFactorService tfs = Mockito.mock(TwoFactorService.class);
        private final TwoFactorAuthenticationSuccessHandler handler = new TwoFactorAuthenticationSuccessHandler(tfa, tfs, guard);

        private String login(Authentication a) throws Exception {
            MockHttpServletRequest req = new MockHttpServletRequest();
            MockHttpServletResponse res = new MockHttpServletResponse();
            handler.onAuthenticationSuccess(req, res, a);
            return res.getRedirectedUrl();
        }

        @Test
        @DisplayName("2차 인증 미사용 — 로그인 완료이므로 건다")
        void noTwoFactor() throws Exception {
            Mockito.when(tfa.isOtpMode()).thenReturn(false);
            assertEquals("/", login(auth("ROLE_USER")));
            Mockito.verify(guard).onLoginCompleted(eq("alice"), any());
        }

        @Test
        @DisplayName("관리자 OTP 예외 — 로그인 완료이므로 건다")
        void adminExempt() throws Exception {
            Mockito.when(tfa.isOtpMode()).thenReturn(true);
            Mockito.when(tfa.isAdminExempt()).thenReturn(true);
            assertEquals("/", login(auth("ROLE_ADMIN")));
            Mockito.verify(guard).onLoginCompleted(eq("alice"), any());
        }

        @Test
        @DisplayName("OTP 모드 — 비밀번호만 통과한 단계라 걸지 않는다")
        void otpPending() throws Exception {
            Mockito.when(tfa.isOtpMode()).thenReturn(true);
            Mockito.when(tfs.isEnrolled("alice")).thenReturn(true);
            assertEquals("/login/otp", login(auth("ROLE_USER")));
            Mockito.verifyNoInteractions(guard);
        }

        @Test
        @DisplayName("비밀번호 만료·초기화 — 강제 변경 화면으로 갈 때는 걸지 않는다(변경 뒤 승격 때 건다)")
        void forcedChangePending() throws Exception {
            Mockito.when(tfa.isOtpMode()).thenReturn(false);
            Mockito.when(tfs.forcePasswordChangeIfExpired(eq("alice"), any(), any())).thenReturn(true);
            assertEquals("/login/password", login(auth("ROLE_USER")));
            Mockito.verifyNoInteractions(guard);
        }
    }

    @Test
    @DisplayName("S6-016: 만료 확인이 DB 오류로 실패하면 이미 저장된 완전 인증 세션을 버리고 로그인 화면으로 보낸다")
    void expiryCheckFailureEndsSession() throws Exception {
        TwoFactorService tfs = Mockito.mock(TwoFactorService.class);
        Mockito.when(tfs.forcePasswordChangeIfExpired(anyString(), any(), any()))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("DB 순간 오류"));
        var handler = new TwoFactorAuthenticationSuccessHandler(Mockito.mock(TwoFactorConfigService.class), tfs, guard);
        // 실제 로그인 필터 — 완전 인증을 세션에 저장한 뒤 성공 핸들러를 부른다
        var filter = new org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter(a -> auth("ROLE_USER"));
        filter.setSecurityContextRepository(new org.springframework.security.web.context.HttpSessionSecurityContextRepository());
        filter.setAuthenticationSuccessHandler(handler);
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/login");
        req.setServletPath("/login");
        var session = new org.springframework.mock.web.MockHttpSession();
        req.setSession(session);
        MockHttpServletResponse res = new MockHttpServletResponse();

        filter.doFilter(req, res, new org.springframework.mock.web.MockFilterChain());

        assertEquals("/login?error=unavailable", res.getRedirectedUrl());
        org.junit.jupiter.api.Assertions.assertTrue(session.isInvalid(), "완전 인증이 든 세션이 남으면 새 비밀번호 없이 들어간다");
        org.junit.jupiter.api.Assertions.assertNull(SecurityContextHolder.getContext().getAuthentication());
        Mockito.verifyNoInteractions(guard);
    }

    @Nested
    @DisplayName("OTP 통과·강제 변경 뒤 승격 (TwoFactorService)")
    class Completion {
        private final UserRepository users = Mockito.mock(UserRepository.class);
        private final CustomUserDetailsService uds = Mockito.mock(CustomUserDetailsService.class);
        private final PasswordPolicyConfigService policy = Mockito.mock(PasswordPolicyConfigService.class);
        private final TwoFactorService svc = new TwoFactorService(users, uds, Mockito.mock(LoginHistoryRecorder.class),
                Mockito.mock(TwoFactorConfigService.class), policy, guard);
        private final MockHttpServletRequest req = new MockHttpServletRequest();
        private final MockHttpServletResponse res = new MockHttpServletResponse();

        @BeforeEach
        void setUp() {
            Mockito.when(uds.loadUserByUsername("alice")).thenReturn(
                    org.springframework.security.core.userdetails.User.withUsername("alice").password("x").roles("USER").build());
            Mockito.when(users.findByUsername("alice")).thenReturn(Optional.of(new User()));
            SecurityContextHolder.getContext().setAuthentication(auth(TwoFactorAuthenticationSuccessHandler.ROLE_PRE_AUTH));
        }

        @Test
        @DisplayName("OTP 통과로 완전 인증 — 건다")
        void otpComplete() {
            Mockito.when(policy.mustChangeAtLogin(any())).thenReturn(false);
            assertEquals(TwoFactorService.LoginCompletion.COMPLETE, svc.completeAuthentication(req, res));
            Mockito.verify(guard).onLoginCompleted("alice", req);
        }

        @Test
        @DisplayName("OTP 통과했지만 비밀번호 변경 필요 — 걸지 않는다")
        void otpThenForcedChange() {
            Mockito.when(policy.mustChangeAtLogin(any())).thenReturn(true);
            assertEquals(TwoFactorService.LoginCompletion.PWD_EXPIRED, svc.completeAuthentication(req, res));
            Mockito.verify(guard, Mockito.never()).onLoginCompleted(anyString(), any());
        }

        @Test
        @DisplayName("강제 변경 뒤 완전 인증 승격 — 건다")
        void upgradeAfterChange() {
            SecurityContextHolder.getContext().setAuthentication(auth(PasswordPolicyConfigService.ROLE_PWD_EXPIRED));
            assertEquals(true, svc.upgradeAfterPasswordChange(req, res));
            Mockito.verify(guard).onLoginCompleted("alice", req);
        }
    }
}
