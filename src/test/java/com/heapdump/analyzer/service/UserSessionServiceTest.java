package com.heapdump.analyzer.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * 사용자 세션 일괄 종료 (보안 조치 S2-002, 2026-12-13).
 *
 * <p>고정하는 계약: ① 그 사용자의 세션을 모두 지우되 {@code keepSessionId} 는 남긴다 ② 한 건이 실패해도 나머지를 지우고 -1
 * ③ 세션 조회 자체가 실패해도 예외를 던지지 않고 -1 — 계정 변경은 이미 저장됐으므로 되돌리지 않는다 ④ 빈 사용자명은 아무것도 안 한다.
 */
class UserSessionServiceTest {

    private JdbcTemplate jdbc;
    private FindByIndexNameSessionRepository<?> repo;
    private UserSessionService svc;
    private EndedSessionRegistry registry;

    @BeforeEach
    void setUp() {
        jdbc = Mockito.mock(JdbcTemplate.class);
        repo = Mockito.mock(FindByIndexNameSessionRepository.class);
        registry = new EndedSessionRegistry();
        svc = new UserSessionService(jdbc, registry);
        ReflectionTestUtils.setField(svc, "sessionRepository", repo);
    }

    private void sessionsOf(String user, String... ids) {
        Mockito.when(jdbc.queryForList(UserSessionService.SESSIONS_OF_SQL, String.class, user)).thenReturn(List.of(ids));
    }

    @Test
    @DisplayName("사용자의 세션을 모두 지우고 지운 수를 돌려준다")
    void terminatesAll() {
        sessionsOf("bob", "s1", "s2");

        assertEquals(2, svc.terminateAllFor("bob", null, "disabled", "admin"));

        Mockito.verify(repo).deleteById("s1");
        Mockito.verify(repo).deleteById("s2");
    }

    @Test
    @DisplayName("keepSessionId(본인이 지금 쓰는 세션)는 남긴다")
    void keepsCurrent() {
        sessionsOf("alice", "cur", "other");

        assertEquals(1, svc.terminateAllFor("alice", "cur", "own-password-change", "alice"));

        Mockito.verify(repo).deleteById("other");
        Mockito.verify(repo, Mockito.never()).deleteById("cur");
    }

    @Test
    @DisplayName("한 건이 실패해도 나머지를 지우고 -1 로 알린다")
    void continuesAfterFailure() {
        sessionsOf("bob", "bad", "ok");
        Mockito.doThrow(new IllegalStateException("db")).when(repo).deleteById("bad");

        assertEquals(-1, svc.terminateAllFor("bob", null, "delete", "admin"));

        Mockito.verify(repo).deleteById("ok");
    }

    @Test
    @DisplayName("세션 조회가 실패해도 예외를 던지지 않고 -1 (계정 변경은 되돌리지 않는다)")
    void lookupFailureIsSwallowed() {
        Mockito.when(jdbc.queryForList(UserSessionService.SESSIONS_OF_SQL, String.class, "bob"))
                .thenThrow(new DataAccessResourceFailureException("down"));

        assertEquals(-1, svc.terminateAllFor("bob", null, "role-change", "admin"));
        Mockito.verifyNoInteractions(repo);
    }

    @Test
    @DisplayName("끊은 세션마다 이유 코드를 기억한다 — 남긴 세션·알리지 않는 사유는 기억하지 않는다")
    void remembersEndedReason() {
        sessionsOf("alice", "cur", "other");
        svc.terminateAllFor("alice", "cur", "own-password-change", "alice");
        assertEquals(EndedSessionRegistry.PASSWORD, registry.codeOf("other"));
        assertEquals(null, registry.codeOf("cur"));

        sessionsOf("bob", "b1");
        svc.terminateAllFor("bob", null, "role-change", "admin");
        assertEquals(EndedSessionRegistry.ROLE, registry.codeOf("b1"));

        sessionsOf("eve", "e1");
        svc.terminateAllFor("eve", null, "something-else", "admin");
        assertEquals(null, registry.codeOf("e1"));
    }

    @Test
    @DisplayName("이유는 세션을 지우기 전에 기억한다 — 지운 직후 도착한 요청도 이유를 받게")
    void remembersBeforeDelete() {
        sessionsOf("bob", "b1");
        Mockito.doAnswer(inv -> {
            assertEquals(EndedSessionRegistry.DELETED, registry.codeOf("b1"), "삭제 시점에 이미 기억돼 있어야 한다");
            return null;
        }).when(repo).deleteById("b1");

        svc.terminateAllFor("bob", null, "delete", "admin");
        Mockito.verify(repo).deleteById("b1");
    }

    @Test
    @DisplayName("동시 로그인: 남길 ID 들(지금 ID·바뀌기 전 ID)을 빼고 끊고, 끊긴 쪽에 concurrent 이유를 남긴다")
    void otherLoginsKeepsAllGivenIds() {
        sessionsOf("alice", "old-id", "pc1", "pc2");

        assertEquals(2, svc.terminateOtherLogins("alice", java.util.Arrays.asList("new-id", "old-id", null), "alice"));

        Mockito.verify(repo).deleteById("pc1");
        Mockito.verify(repo).deleteById("pc2");
        Mockito.verify(repo, Mockito.never()).deleteById("old-id");
        assertEquals(EndedSessionRegistry.CONCURRENT, registry.codeOf("pc1"));
        assertEquals(null, registry.codeOf("old-id"));
    }

    @Test
    @DisplayName("동시 로그인: 다른 세션이 없으면 아무것도 지우지 않고 0")
    void otherLoginsNoneIsQuiet() {
        sessionsOf("alice", "cur");
        assertEquals(0, svc.terminateOtherLogins("alice", List.of("cur"), "alice"));
        sessionsOf("bob");
        assertEquals(0, svc.terminateOtherLogins("bob", List.of("cur"), "bob"));
        Mockito.verifyNoInteractions(repo);
    }

    @Test
    @DisplayName("동시 로그인: 조회가 실패해도 예외 없이 -1 (로그인은 계속)")
    void otherLoginsLookupFailure() {
        Mockito.when(jdbc.queryForList(UserSessionService.SESSIONS_OF_SQL, String.class, "alice"))
                .thenThrow(new DataAccessResourceFailureException("down"));
        assertEquals(-1, svc.terminateOtherLogins("alice", null, "alice"));
        Mockito.verifyNoInteractions(repo);
    }

    @Test
    @DisplayName("빈 사용자명은 조회도 하지 않는다")
    void blankUsername() {
        assertEquals(0, svc.terminateAllFor(null, null, "delete", "admin"));
        assertEquals(0, svc.terminateAllFor("", null, "delete", "admin"));
        Mockito.verifyNoInteractions(jdbc, repo);
    }

    @Test
    @DisplayName("단건 종료: 없는 세션은 GONE, 요청한 본인 세션은 SELF 이고 지우지 않는다")
    void singleGoneOrSelf() {
        Mockito.when(jdbc.queryForList(UserSessionService.BY_HANDLE_SQL, "gone")).thenReturn(Collections.emptyList());
        Mockito.when(jdbc.queryForList(UserSessionService.BY_HANDLE_SQL, "mine"))
                .thenReturn(List.of(java.util.Map.of("SESSION_ID", "cur", "PRINCIPAL_NAME", "admin")));

        assertEquals(UserSessionService.TerminateResult.GONE, svc.terminateByHandle("gone", "cur", "admin"));
        assertEquals(UserSessionService.TerminateResult.SELF, svc.terminateByHandle("mine", "cur", "admin"));
        Mockito.verify(repo, Mockito.never()).deleteById(anyString());
    }

    @Test
    @DisplayName("Spring Session 저장소가 없으면 속성 → 세션 순으로 직접 지운다")
    void fallbackDeletesChildFirst() {
        ReflectionTestUtils.setField(svc, "sessionRepository", null);
        sessionsOf("bob", "s1");

        assertEquals(1, svc.terminateAllFor("bob", null, "delete", "admin"));

        org.mockito.InOrder order = Mockito.inOrder(jdbc);
        order.verify(jdbc).update(Mockito.startsWith("DELETE FROM SPRING_SESSION_ATTRIBUTES"), Mockito.eq("s1"));
        order.verify(jdbc).update("DELETE FROM SPRING_SESSION WHERE SESSION_ID = ?", "s1");
    }
}
