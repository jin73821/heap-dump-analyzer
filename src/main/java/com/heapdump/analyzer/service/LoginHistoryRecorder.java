package com.heapdump.analyzer.service;

import com.heapdump.analyzer.model.entity.LoginHistory;
import com.heapdump.analyzer.repository.LoginHistoryRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;

/**
 * login_history 기록 공용 컴포넌트.
 * AuthEventListener(폼 로그인 이벤트)와 TwoFactorService(OTP 단계 성공/실패)가 공유한다.
 * ip/userAgent/truncate 헬퍼는 기존 AuthEventListener 의 private 메서드를 추출한 것.
 */
@Component
public class LoginHistoryRecorder {

    private static final Logger logger = LoggerFactory.getLogger(LoginHistoryRecorder.class);

    private final LoginHistoryRepository repository;

    public LoginHistoryRecorder(LoginHistoryRepository repository) {
        this.repository = repository;
    }

    /** 완전 인증 성공 기록 (sessionId 포함 — 활성 세션 매칭용) */
    public void recordSuccess(String username, HttpServletRequest req) {
        try {
            LoginHistory h = new LoginHistory();
            h.setUsername(truncate(username, 100));
            h.setLoginAt(LocalDateTime.now());
            h.setStatus(LoginHistory.Status.SUCCESS);
            if (req != null) {
                h.setIp(truncate(extractIp(req), 64));
                h.setUserAgent(truncate(req.getHeader("User-Agent"), 512));
                if (req.getSession(false) != null) {
                    h.setSessionId(truncate(req.getSession(false).getId(), 64));
                }
            }
            repository.save(h);
        } catch (Exception e) {
            logger.warn("[LoginHistory] 성공 기록 실패: {}", e.toString());
        }
    }

    /**
     * 세션 ID 가 바뀐 뒤 로그인 성공 기록을 새 ID 로 옮긴다(보안 조치 S2-006). 실패해도 로그인은 계속한다 —
     * 활성 세션 화면에서 그 세션의 IP·브라우저가 비어 보일 뿐이다.
     */
    public void moveSessionId(String oldId, String newId) {
        if (oldId == null || newId == null || oldId.equals(newId)) return;
        try {
            repository.updateSessionId(truncate(oldId, 64), truncate(newId, 64));
        } catch (Exception e) {
            logger.warn("[LoginHistory] 세션 ID 이동 실패: {}", e.toString());
        }
    }

    /** 인증 실패 기록 (사유 포함) */
    public void recordFailure(String username, String reason, HttpServletRequest req) {
        try {
            LoginHistory h = new LoginHistory();
            h.setUsername(truncate(username, 100));
            h.setLoginAt(LocalDateTime.now());
            h.setStatus(LoginHistory.Status.FAILURE);
            h.setFailureReason(truncate(reason, 200));
            if (req != null) {
                h.setIp(truncate(extractIp(req), 64));
                h.setUserAgent(truncate(req.getHeader("User-Agent"), 512));
            }
            repository.save(h);
        } catch (Exception e) {
            logger.warn("[LoginHistory] 실패 기록 실패: {}", e.toString());
        }
    }

    /**
     * 클라이언트 IP — 신뢰 프록시가 보낸 헤더만 믿는다({@link com.heapdump.analyzer.util.ClientIp}, 보안 조치 S1-011).
     * 종전엔 X-Forwarded-For 등을 무조건 믿어 로그인 이력의 IP 를 헤더 한 줄로 위조할 수 있었다.
     */
    public static String extractIp(HttpServletRequest req) {
        return com.heapdump.analyzer.util.ClientIp.resolve(req);
    }

    public static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}
