package com.heapdump.analyzer.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.session.Session;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 로그인 세션 종료 — 관리자의 활성 세션 종료(단건·일괄)와 계정 변경 시 사용자 세션 일괄 종료가 함께 쓴다.
 *
 * <p>Spring Security 는 로그인할 때 만든 SecurityContext(사용자명·권한)를 세션에 저장해 두고 요청마다 그대로 쓴다.
 * 그래서 계정을 비활성화·삭제하거나 역할·비밀번호·OTP 를 바꿔도 이미 열린 세션은 유휴 만료까지 옛 권한으로 동작했다
 * (보안 조치 S2-002, 2026-12-13). 계정 변경 경로는 변경을 저장한 <b>뒤</b> {@link #terminateAllFor} 를 부른다.
 *
 * <p>세션 ID 는 그 자체가 자격이므로 로그에 쓰지 않는다(AUTH_SECURITY.md 함정 2).
 */
@Service
public class UserSessionService {

    private static final Logger logger = LoggerFactory.getLogger(UserSessionService.class);

    static final String BY_HANDLE_SQL = "SELECT SESSION_ID, PRINCIPAL_NAME FROM SPRING_SESSION WHERE PRIMARY_ID = ?";
    static final String SESSIONS_OF_SQL = "SELECT SESSION_ID FROM SPRING_SESSION WHERE PRINCIPAL_NAME = ?";

    /** 동시 로그인 제한으로 끊을 때의 감사 사유 — 끊긴 쪽에는 {@link EndedSessionRegistry#CONCURRENT} 문구가 간다. */
    public static final String REASON_CONCURRENT_LOGIN = "concurrent-login";

    private final JdbcTemplate jdbcTemplate;
    /** 끊긴 이유 — 사용자가 일반 만료로 오해하지 않게 다음 요청에서 알린다. */
    private final EndedSessionRegistry endedSessions;

    /** Spring Session JDBC 가 있으면 표준 경로로 지운다(속성 테이블 정합성). 없으면 직접 DELETE. */
    @Autowired(required = false)
    private FindByIndexNameSessionRepository<? extends Session> sessionRepository;

    public UserSessionService(JdbcTemplate jdbcTemplate, EndedSessionRegistry endedSessions) {
        this.jdbcTemplate = jdbcTemplate;
        this.endedSessions = endedSessions;
    }

    /** {@link #terminateByHandle} 결과. */
    public enum TerminateResult { TERMINATED, GONE, SELF }

    /**
     * 세션 1건 종료. {@code handle} 은 {@code SPRING_SESSION.PRIMARY_ID} 다 — 세션 ID 는 그대로 쿠키가 되는 자격이라
     * 관리자 화면에도 내보내지 않는다(보안 조치 S5-014). PRIMARY_ID 로는 로그인할 수 없다.
     * {@code currentSessionId}(요청한 관리자의 세션)와 같으면 지우지 않는다.
     */
    public TerminateResult terminateByHandle(String handle, String currentSessionId, String by) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(BY_HANDLE_SQL, handle);
        if (rows.isEmpty()) return TerminateResult.GONE;
        String sessionId = String.valueOf(rows.get(0).get("SESSION_ID"));
        if (sessionId.equals(currentSessionId)) return TerminateResult.SELF;
        delete(sessionId);
        logger.info("[Session] action=terminate target={} by={}", rows.get(0).get("PRINCIPAL_NAME"), by);
        return TerminateResult.TERMINATED;
    }

    /**
     * 사용자의 로그인 세션을 모두 종료한다. {@code keepSessionId} 가 있으면 그 세션은 남긴다
     * (본인이 자기 비밀번호·OTP 를 바꾼 경우 — 지금 쓰는 화면은 유지하고 다른 곳의 세션만 끊는다).
     *
     * <p>계정 변경은 이미 저장된 뒤라 여기서 실패해도 변경을 되돌리지 않는다 — 실패는 WARN 으로 남기고 -1 을 돌려준다
     * (관리자는 활성 세션 화면에서 수동으로 끊을 수 있다).
     *
     * @param reason 감사 로그용 사유(disabled·role-change·password-set·password-reset-required·otp-reset·delete·
     *               own-password-change·own-otp-reset·forced-password-change). 동시 로그인은 {@link #terminateOtherLogins}
     * @return 끊은 세션 수, 실패 시 -1
     */
    public int terminateAllFor(String username, String keepSessionId, String reason, String by) {
        return terminateSessionsOf(username, keepSessionId == null ? Set.of() : Set.of(keepSessionId), reason, by, false);
    }

    /**
     * 동시 로그인 제한(2026-12-14) — 방금 로그인을 끝낸 세션만 남기고 그 사용자의 다른 세션을 끊는다.
     * {@code keepSessionIds} 에는 지금 세션 ID 와, 로그인 때 ID 가 바뀌었으면 바뀌기 전 ID(쿠키로 온 값)를 함께 넣는다
     * — 바뀐 ID 는 요청이 끝나야 DB 에 저장되므로 그 사이 DB 에는 옛 ID 로 남아 있다(AUTH_SECURITY.md 함정 108).
     * 끊을 세션이 없으면 로그를 남기지 않는다(로그인마다 한 줄씩 쌓이지 않게).
     *
     * @return 끊은 세션 수, 실패 시 -1
     */
    public int terminateOtherLogins(String username, Collection<String> keepSessionIds, String by) {
        Set<String> keep = new HashSet<>();
        if (keepSessionIds != null) keepSessionIds.stream().filter(Objects::nonNull).forEach(keep::add);
        return terminateSessionsOf(username, keep, REASON_CONCURRENT_LOGIN, by, true);
    }

    private int terminateSessionsOf(String username, Set<String> keep, String reason, String by, boolean quietWhenNone) {
        if (username == null || username.isEmpty()) return 0;
        try {
            List<String> ids = jdbcTemplate.queryForList(SESSIONS_OF_SQL, String.class, username);
            if (quietWhenNone && keep.containsAll(ids)) return 0;
            String endedCode = EndedSessionRegistry.codeFor(reason);
            int terminated = 0, failed = 0;
            boolean kept = false;
            for (String id : ids) {
                if (keep.contains(id)) { kept = true; continue; }
                try {
                    // 지우기 전에 기억한다 — 지운 직후 도착한 요청도 이유를 받게
                    endedSessions.remember(id, endedCode);
                    delete(id);
                    terminated++;
                } catch (Exception e) {
                    failed++;
                    logger.warn("[Session] action=terminate-user 세션 1건 삭제 실패 target={} by={}: {}", username, by, e.toString());
                }
            }
            logger.info("[Session] action=terminate-user target={} reason={} terminated={} failed={} keptCurrent={} by={}",
                    username, reason, terminated, failed, kept, by);
            return failed == 0 ? terminated : -1;
        } catch (Exception e) {
            logger.warn("[Session] action=terminate-user FAILED target={} reason={} by={} — 활성 세션 화면에서 수동 종료 필요: {}",
                    username, reason, by, e.toString());
            return -1;
        }
    }

    private void delete(String sessionId) {
        if (sessionRepository != null) {
            sessionRepository.deleteById(sessionId);
        } else {
            // 폴백: 직접 삭제 (자식 → 부모 순)
            jdbcTemplate.update(
                    "DELETE FROM SPRING_SESSION_ATTRIBUTES WHERE SESSION_PRIMARY_ID IN " +
                            "(SELECT PRIMARY_ID FROM SPRING_SESSION WHERE SESSION_ID = ?)",
                    sessionId);
            jdbcTemplate.update("DELETE FROM SPRING_SESSION WHERE SESSION_ID = ?", sessionId);
        }
    }
}
