package com.heapdump.analyzer.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;

import java.util.Collection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/**
 * 동시 로그인 제한 실행 (2026-12-14, S2-006 후속).
 *
 * <p>고정하는 계약: ① 꺼져 있으면 세션 저장소를 건드리지 않는다 ② 켜져 있으면 지금 세션 ID 와 쿠키로 온 ID(로그인 때 ID 가
 * 바뀌기 전 값 — DB 에는 요청이 끝날 때까지 이 ID 로 남아 있다, 함정 108)를 둘 다 남긴다 ③ 실패해도 예외를 내지 않는다
 * (로그인은 계속 진행).
 */
class ConcurrentLoginGuardTest {

    private ConcurrentLoginConfigService config;
    private UserSessionService sessions;
    private ConcurrentLoginGuard guard;

    @BeforeEach
    void setUp() {
        config = Mockito.mock(ConcurrentLoginConfigService.class);
        sessions = Mockito.mock(UserSessionService.class);
        guard = new ConcurrentLoginGuard(config, sessions);
    }

    @SuppressWarnings("unchecked")
    private Collection<String> keptIds() {
        ArgumentCaptor<Collection<String>> keep = ArgumentCaptor.forClass(Collection.class);
        Mockito.verify(sessions).terminateOtherLogins(eq("alice"), keep.capture(), eq("alice"));
        return keep.getValue();
    }

    @Test
    @DisplayName("꺼져 있으면 아무것도 하지 않는다")
    void disabledDoesNothing() {
        Mockito.when(config.isEnabled()).thenReturn(false);
        assertEquals(0, guard.onLoginCompleted("alice", new MockHttpServletRequest()));
        Mockito.verifyNoInteractions(sessions);
    }

    @Test
    @DisplayName("켜져 있으면 지금 세션 ID 와 쿠키로 온(바뀌기 전) ID 를 남기고 나머지를 끊는다")
    void keepsCurrentAndRequestedIds() {
        Mockito.when(config.isEnabled()).thenReturn(true);
        Mockito.when(sessions.terminateOtherLogins(anyString(), anyCollection(), anyString())).thenReturn(2);
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setSession(new MockHttpSession(null, "new-id"));
        req.setRequestedSessionId("old-id");

        assertEquals(2, guard.onLoginCompleted("alice", req));

        Collection<String> keep = keptIds();
        assertTrue(keep.contains("new-id") && keep.contains("old-id"), keep.toString());
    }

    @Test
    @DisplayName("세션·쿠키가 없어도 동작한다 (null 은 서비스가 거른다)")
    void noSessionNoCookie() {
        Mockito.when(config.isEnabled()).thenReturn(true);
        guard.onLoginCompleted("alice", new MockHttpServletRequest());
        Collection<String> keep = keptIds();
        assertTrue(keep.stream().allMatch(id -> id == null), keep.toString());
    }

    @Test
    @DisplayName("세션 종료가 예외를 던져도 로그인을 막지 않는다 — -1")
    void failureDoesNotThrow() {
        Mockito.when(config.isEnabled()).thenReturn(true);
        Mockito.when(sessions.terminateOtherLogins(anyString(), any(), anyString()))
                .thenThrow(new IllegalStateException("db down"));
        assertEquals(-1, guard.onLoginCompleted("alice", new MockHttpServletRequest()));
    }

    @Test
    @DisplayName("사용자명이나 요청이 없으면 아무것도 하지 않는다")
    void nullInputs() {
        Mockito.when(config.isEnabled()).thenReturn(true);
        assertEquals(0, guard.onLoginCompleted(null, new MockHttpServletRequest()));
        assertEquals(0, guard.onLoginCompleted("alice", null));
        Mockito.verifyNoInteractions(sessions);
    }
}
