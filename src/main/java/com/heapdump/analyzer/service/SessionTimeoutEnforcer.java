package com.heapdump.analyzer.service;

import jakarta.servlet.http.HttpSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 세션 무동작 만료 시간을 <b>이미 열린 세션에도</b> 적용한다 (2026-12-19, 보안 조치 S2-006 후속 — AUTH_SECURITY.md 함정 122).
 *
 * <p>세션 저장소의 기본값({@code setDefaultMaxInactiveInterval})은 새로 만들어지는 세션에만 쓰인다. 세션마다
 * {@code SPRING_SESSION.MAX_INACTIVE_INTERVAL} 을 따로 갖고 있어, 관리자가 3시간을 30분으로 줄여도 열린 세션은 3시간을
 * 다 쓰고서야 끝났다. 여기서 설정보다 긴 세션 행을 설정값으로 <b>줄인다</b>(늘릴 때는 건드리지 않는다 — 열린 세션은 짧은 쪽이 안전하다).
 * Spring Session JDBC 4.1.2 는 세션을 읽을 때 {@code LAST_ACCESS_TIME + MAX_INACTIVE_INTERVAL} 로 만료를 판정하므로,
 * 줄인 시간보다 오래 쉬고 있던 세션은 다음 요청에서 바로 만료된다. {@code EXPIRY_TIME} 도 함께 고쳐 10분 정리 작업과 활성 세션
 * 화면이 같은 값을 보게 한다.
 *
 * <p><b>한 번 바꾸고 끝내면 안 되는 이유.</b> Spring Session 은 요청이 끝날 때 그 요청을 시작할 때 읽은
 * {@code MAX_INACTIVE_INTERVAL} 을 그대로 다시 쓴다. 바꾸는 순간 진행 중이던 다른 사용자의 요청(상태 폴링, 긴 업로드)이
 * 옛 값을 되돌려 놓는다. 그래서 1분마다 다시 줄인다 — 평소엔 바뀌는 행이 없다. 바꾸는 관리자 자신의 세션은 메모리 값도 줄여
 * 요청 끝의 저장이 되돌리지 않게 한다.
 *
 * <p>기동 때는 세션 저장소 기본값도 설정값으로 맞춘다 — 외부 {@code application.properties} 를 못 찾는 배포(동기화 생략)에서
 * 화면에 보이는 값과 실제 만료 시간이 어긋나지 않게.
 */
@Component
public class SessionTimeoutEnforcer {

    private static final Logger logger = LoggerFactory.getLogger(SessionTimeoutEnforcer.class);

    /** 설정보다 긴 세션만 줄인다. 시각 열은 epoch 밀리초, 간격 열은 초. */
    static final String CAP_SQL = "UPDATE SPRING_SESSION SET MAX_INACTIVE_INTERVAL = ?, "
            + "EXPIRY_TIME = LAST_ACCESS_TIME + ? WHERE MAX_INACTIVE_INTERVAL > ?";

    private final JdbcTemplate jdbcTemplate;
    private final HeapDumpAnalyzerService settings;
    private final ObjectProvider<JdbcIndexedSessionRepository> sessionRepository;
    /** DB 장애 중 1분마다 같은 WARN 을 쌓지 않으려고 — 실패가 시작될 때와 회복될 때만 남긴다. */
    private volatile boolean failing;

    public SessionTimeoutEnforcer(JdbcTemplate jdbcTemplate, HeapDumpAnalyzerService settings,
                                  ObjectProvider<JdbcIndexedSessionRepository> sessionRepository) {
        this.jdbcTemplate = jdbcTemplate;
        this.settings = settings;
        this.sessionRepository = sessionRepository;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        int minutes = settings.getSessionTimeoutMinutes();
        applyDefault(minutes);
        logger.info("[Session] action=timeout-apply minutes={}", minutes);
        capOpenSessions(minutes, "startup");
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    public void periodic() {
        capOpenSessions(settings.getSessionTimeoutMinutes(), "periodic");
    }

    /**
     * 관리자가 값을 바꾼 직후(설정 저장이 끝난 뒤) 부른다.
     *
     * @param current 바꾸는 관리자의 세션 — 메모리 값도 줄여야 이 요청 끝의 저장이 옛 값을 되돌리지 않는다
     * @return 줄인 열린 세션 수(DB 실패면 -1 — 1분 뒤 주기 작업이 다시 한다)
     */
    public int onChanged(int minutes, HttpSession current) {
        applyDefault(minutes);
        int seconds = minutes * 60;
        if (current != null) {
            try {
                if (current.getMaxInactiveInterval() > seconds) current.setMaxInactiveInterval(seconds);
            } catch (IllegalStateException e) {
                logger.debug("[Session] 현재 세션이 이미 무효화됨: {}", e.getMessage());
            }
        }
        return capOpenSessions(minutes, "change");
    }

    /** 설정보다 긴 열린 세션을 설정값으로 줄인다. */
    int capOpenSessions(int minutes, String trigger) {
        int seconds = minutes * 60;
        try {
            int n = jdbcTemplate.update(CAP_SQL, seconds, seconds * 1000L, seconds);
            if (failing) {
                failing = false;
                logger.info("[Session] action=timeout-cap recovered trigger={}", trigger);
            }
            if (n > 0) {
                logger.info("[Session] action=timeout-cap minutes={} sessions={} trigger={}", minutes, n, trigger);
            }
            return n;
        } catch (DataAccessException e) {
            if (!failing) {
                logger.warn("[Session] action=timeout-cap FAILED minutes={} trigger={} — 1분 뒤 다시 한다: {}",
                        minutes, trigger, e.getMessage());
            } else {
                logger.debug("[Session] action=timeout-cap still failing trigger={}: {}", trigger, e.getMessage());
            }
            failing = true;
            return -1;
        }
    }

    private void applyDefault(int minutes) {
        JdbcIndexedSessionRepository repo = sessionRepository.getIfAvailable();
        if (repo == null) {
            logger.warn("[Session] action=timeout-apply skipped — JDBC 세션 저장소 없음, minutes={}", minutes);
            return;
        }
        repo.setDefaultMaxInactiveInterval(Duration.ofMinutes(minutes));
    }
}
