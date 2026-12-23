package com.heapdump.analyzer.config;

import com.heapdump.analyzer.service.ConcurrentLoginGuard;
import com.heapdump.analyzer.service.TwoFactorConfigService;
import com.heapdump.analyzer.service.TwoFactorService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.stereotype.Component;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.util.List;

/**
 * 폼 로그인(1차 인증) 성공 핸들러.
 *
 * mode != otp: 기존 defaultSuccessUrl("/", true) 시맨틱 그대로 — 추가 오버헤드 없음.
 * mode == otp: SecurityContext 를 ROLE_PRE_AUTH 부분 인증 토큰으로 교체 후
 *              OTP 검증(등록) 페이지로 리다이렉트. 인가 규칙이 hasAnyRole("ADMIN","USER") 라
 *              부분 인증 상태로는 다른 어떤 경로도 접근 불가 (구조적 우회 차단).
 *
 * Security 6 는 SecurityContext 자동 저장을 보장하지 않으므로 saveContext() 명시 호출 필수.
 *
 * 동시 로그인 제한(2026-12-14)은 여기서 완전 인증으로 끝나는 두 분기(2FA 미사용·관리자 OTP 예외)에서만 건다.
 * OTP 로 넘기는 분기는 비밀번호만 통과한 상태라 걸지 않는다 — OTP 통과 때 TwoFactorService 가 건다(함정 108).
 */
@Component
public class TwoFactorAuthenticationSuccessHandler implements AuthenticationSuccessHandler {

    private static final Logger logger = LoggerFactory.getLogger(TwoFactorAuthenticationSuccessHandler.class);

    public static final String ROLE_PRE_AUTH = "ROLE_PRE_AUTH";

    private final TwoFactorConfigService twoFactorConfig;
    private final TwoFactorService twoFactorService;
    private final ConcurrentLoginGuard concurrentLogin;
    private final HttpSessionSecurityContextRepository contextRepository = new HttpSessionSecurityContextRepository();

    public TwoFactorAuthenticationSuccessHandler(TwoFactorConfigService twoFactorConfig,
                                                 TwoFactorService twoFactorService,
                                                 ConcurrentLoginGuard concurrentLogin) {
        this.twoFactorConfig = twoFactorConfig;
        this.twoFactorService = twoFactorService;
        this.concurrentLogin = concurrentLogin;
    }

    @Override
    public void onAuthenticationSuccess(HttpServletRequest request, HttpServletResponse response,
                                        Authentication authentication) throws IOException {
        if (!twoFactorConfig.isOtpMode()) {
            // 2FA 미사용/SSO 모드: 1차 인증이 곧 최종 완료 지점 → 비밀번호 만료 검사
            finishOrForceChange(authentication.getName(), request, response);
            return;
        }

        // 관리자 OTP 예외 정책: 관리자는 OTP 단계를 건너뛰고 즉시 완전 인증 (여기서 만료 검사)
        if (isAdmin(authentication) && twoFactorConfig.isAdminExempt()) {
            finishOrForceChange(authentication.getName(), request, response);
            return;
        }

        String username = authentication.getName();
        UsernamePasswordAuthenticationToken preAuth = UsernamePasswordAuthenticationToken.authenticated(
                username, null, List.of(new SimpleGrantedAuthority(ROLE_PRE_AUTH)));
        SecurityContext ctx = SecurityContextHolder.createEmptyContext();
        ctx.setAuthentication(preAuth);
        SecurityContextHolder.setContext(ctx);
        contextRepository.saveContext(ctx, request, response);

        response.sendRedirect(twoFactorService.isEnrolled(username) ? "/login/otp" : "/login/otp/setup");
    }

    /**
     * 로그인 최종 완료 처리: 비밀번호 만료면 부분 인증(ROLE_PWD_EXPIRED)으로 강등 후
     * 강제 변경 페이지로, 아니면 "/" 로 이동.
     */
    private void finishOrForceChange(String username, HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        boolean mustChange;
        try {
            mustChange = twoFactorService.forcePasswordChangeIfExpired(username, request, response);
        } catch (RuntimeException e) {
            // 로그인 필터가 완전 인증을 이미 세션에 저장한 뒤다 — 그대로 두면 새 비밀번호를 정하지 않고 들어간다(보안 조치 S6-016, 함정 135)
            logger.warn("[PwdPolicy] action=login-check FAILED user={} — 만료 여부를 확인하지 못해 로그인을 취소: {}", username, e.toString());
            SecurityContextHolder.clearContext();
            HttpSession session = request.getSession(false);
            if (session != null) session.invalidate();
            response.sendRedirect("/login?error=unavailable");
            return;
        }
        if (mustChange) {
            response.sendRedirect("/login/password");   // 동시 로그인 제한은 변경 뒤 승격 때 건다
        } else {
            concurrentLogin.onLoginCompleted(username, request);
            response.sendRedirect("/");
        }
    }

    private static boolean isAdmin(Authentication auth) {
        return auth.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
    }
}
