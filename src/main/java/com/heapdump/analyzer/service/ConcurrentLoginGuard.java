package com.heapdump.analyzer.service;

import com.heapdump.analyzer.util.ClientIp;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 동시 로그인 제한 실행 (2026-12-14, 보안 조치 S2-006 후속). 설정은 {@link ConcurrentLoginConfigService}.
 *
 * <p>로그인을 <b>끝낸</b> 지점에서만 부른다 — 완전 인증이 세션에 저장되는 곳 네 군데:
 * 2차 인증을 쓰지 않을 때의 1차 성공, 관리자 OTP 예외의 1차 성공(이상 {@code TwoFactorAuthenticationSuccessHandler}),
 * OTP 통과({@code TwoFactorService.completeAuthentication}), 강제 비밀번호 변경 뒤 승격
 * ({@code TwoFactorService.upgradeAfterPasswordChange}). OTP 모드의 1차(비밀번호) 성공에서 부르면 비밀번호만 아는 사람이
 * OTP 화면까지 와서 정상 사용자를 계속 끊을 수 있으므로 거기서는 부르지 않는다(AUTH_SECURITY.md 함정 108).
 *
 * <p>새 로그인을 막지 않고 옛 세션을 끊는다 — 막는 방식은 브라우저를 닫고 떠난 세션이 유휴 만료(운영 3시간)까지 본인의
 * 재로그인도 막는다. 실패해도 로그인은 그대로 진행한다(예외를 밖으로 내지 않는다).
 */
@Component
public class ConcurrentLoginGuard {

    private static final Logger logger = LoggerFactory.getLogger(ConcurrentLoginGuard.class);

    private final ConcurrentLoginConfigService config;
    private final UserSessionService userSessions;

    public ConcurrentLoginGuard(ConcurrentLoginConfigService config, UserSessionService userSessions) {
        this.config = config;
        this.userSessions = userSessions;
    }

    /**
     * 제한이 켜져 있으면 {@code username} 의 다른 세션을 끊는다.
     *
     * @return 끊은 세션 수(꺼져 있거나 없으면 0, 실패 시 -1)
     */
    public int onLoginCompleted(String username, HttpServletRequest request) {
        if (!config.isEnabled() || username == null || request == null) return 0;
        try {
            List<String> keep = new ArrayList<>(2);
            HttpSession session = request.getSession(false);
            if (session != null) keep.add(session.getId());
            // 로그인 때 ID 를 바꾼 경우 DB 에는 요청이 끝날 때까지 옛 ID(= 쿠키로 온 값)로 남아 있다 — 그것도 지금 세션이다
            keep.add(request.getRequestedSessionId());
            int n = userSessions.terminateOtherLogins(username, keep, username);
            if (n != 0) {
                logger.info("[Session] action=concurrent-login user={} ip={} terminated={}",
                        username, ClientIp.resolve(request), n);
            }
            return n;
        } catch (Exception e) {
            logger.warn("[Session] action=concurrent-login FAILED user={} — 로그인은 계속 진행: {}", username, e.toString());
            return -1;
        }
    }
}
