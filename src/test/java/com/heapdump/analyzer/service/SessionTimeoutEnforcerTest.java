package com.heapdump.analyzer.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.session.MapSession;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/**
 * 줄인 세션 시간을 열린 세션에도 바로 적용한다 (2026-12-19, 보안 조치 S2-006 후속 — AUTH_SECURITY.md 함정 122).
 *
 * <p>고정하는 것: ① 설정보다 긴 세션 행만 줄이는 SQL·인자(초·밀리초) ② 바꾸는 관리자 세션의 메모리 값도 줄인다
 * (요청 끝 저장이 되돌리지 않게) — 짧은 세션은 늘리지 않는다 ③ 1분 주기로 다시 줄인다(진행 중이던 요청이 되돌린 행)
 * ④ DB 실패는 삼키고 -1 ⑤ 기동 때 저장소 기본값과 열린 세션 ⑥ Spring Session 은 읽을 때 마지막 접근 + 간격으로 만료를 판정한다.
 */
class SessionTimeoutEnforcerTest {

    private final JdbcTemplate jdbc = Mockito.mock(JdbcTemplate.class);
    private final HeapDumpAnalyzerService settings = Mockito.mock(HeapDumpAnalyzerService.class);
    private final JdbcIndexedSessionRepository repo = Mockito.mock(JdbcIndexedSessionRepository.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<JdbcIndexedSessionRepository> provider = Mockito.mock(ObjectProvider.class);
    private SessionTimeoutEnforcer enforcer;

    @BeforeEach
    void setUp() {
        Mockito.when(provider.getIfAvailable()).thenReturn(repo);
        enforcer = new SessionTimeoutEnforcer(jdbc, settings, provider);
    }

    @Test
    @DisplayName("SQL — 설정보다 긴 행만, 간격은 초·만료 시각은 마지막 접근 + 밀리초")
    void capSql() {
        assertTrue(SessionTimeoutEnforcer.CAP_SQL.contains("WHERE MAX_INACTIVE_INTERVAL > ?"), "늘릴 때 짧은 세션을 늘리면 안 된다");
        assertTrue(SessionTimeoutEnforcer.CAP_SQL.contains("EXPIRY_TIME = LAST_ACCESS_TIME + ?"));
        Mockito.when(jdbc.update(eq(SessionTimeoutEnforcer.CAP_SQL), eq(1800), eq(1_800_000L), eq(1800))).thenReturn(3);
        assertEquals(3, enforcer.capOpenSessions(30, "test"));
    }

    @Test
    @DisplayName("값을 바꾼 직후 — 저장소 기본값, 관리자 세션 메모리 값, 열린 세션 행을 모두 줄인다")
    void onChangedShortensEverything() {
        MockHttpSession admin = new MockHttpSession();
        admin.setMaxInactiveInterval(180 * 60);
        Mockito.when(jdbc.update(eq(SessionTimeoutEnforcer.CAP_SQL), eq(1800), eq(1_800_000L), eq(1800))).thenReturn(5);

        assertEquals(5, enforcer.onChanged(30, admin));
        assertEquals(1800, admin.getMaxInactiveInterval(), "요청 끝 저장이 옛 180분을 되돌려 쓰면 안 된다");
        Mockito.verify(repo).setDefaultMaxInactiveInterval(Duration.ofMinutes(30));
    }

    @Test
    @DisplayName("늘릴 때 — 관리자 세션의 짧은 값은 그대로(늘리지 않는다)")
    void onChangedDoesNotExtendCurrent() {
        MockHttpSession admin = new MockHttpSession();
        admin.setMaxInactiveInterval(30 * 60);
        enforcer.onChanged(180, admin);
        assertEquals(1800, admin.getMaxInactiveInterval());
        Mockito.verify(repo).setDefaultMaxInactiveInterval(Duration.ofMinutes(180));
        Mockito.verify(jdbc).update(SessionTimeoutEnforcer.CAP_SQL, 10800, 10_800_000L, 10800);
    }

    @Test
    @DisplayName("주기 작업 — 지금 설정값으로 다시 줄인다, 1분 간격")
    void periodicUsesCurrentSetting() throws Exception {
        Mockito.when(settings.getSessionTimeoutMinutes()).thenReturn(20);
        enforcer.periodic();
        Mockito.verify(jdbc).update(SessionTimeoutEnforcer.CAP_SQL, 1200, 1_200_000L, 1200);
        Scheduled s = SessionTimeoutEnforcer.class.getMethod("periodic").getAnnotation(Scheduled.class);
        assertNotNull(s, "주기 작업이 없으면 진행 중이던 요청이 되돌린 행이 옛 시간으로 남는다");
        assertEquals(60_000, s.fixedDelay());
    }

    @Test
    @DisplayName("기동 — 저장소 기본값을 설정값으로 맞추고 열린 세션도 줄인다")
    void onReady() {
        Mockito.when(settings.getSessionTimeoutMinutes()).thenReturn(60);
        enforcer.onReady();
        Mockito.verify(repo).setDefaultMaxInactiveInterval(Duration.ofMinutes(60));
        Mockito.verify(jdbc).update(SessionTimeoutEnforcer.CAP_SQL, 3600, 3_600_000L, 3600);
    }

    @Test
    @DisplayName("DB 실패 — 예외를 밖으로 내지 않고 -1, 회복하면 다시 건수를 돌려준다")
    void dbFailureSwallowed() {
        Mockito.when(jdbc.update(anyString(), anyInt(), anyLong(), anyInt()))
                .thenThrow(new DataAccessResourceFailureException("down"))
                .thenThrow(new DataAccessResourceFailureException("down"))
                .thenReturn(2);
        assertEquals(-1, enforcer.capOpenSessions(30, "periodic"));
        assertEquals(-1, enforcer.capOpenSessions(30, "periodic"));
        assertEquals(2, enforcer.capOpenSessions(30, "periodic"));
    }

    @Test
    @DisplayName("저장소가 없어도(이례적) 예외 없이 진행")
    void noRepository() {
        Mockito.when(provider.getIfAvailable()).thenReturn(null);
        enforcer.onChanged(30, null);
        Mockito.verify(jdbc).update(SessionTimeoutEnforcer.CAP_SQL, 1800, 1_800_000L, 1800);
    }

    @Test
    @DisplayName("근거 — Spring Session 은 마지막 접근 + 간격으로 만료를 판정한다(DB 의 간격을 줄이면 오래 쉰 세션은 다음 읽기에서 만료)")
    void springSessionExpiryIsLastAccessPlusInterval() {
        MapSession idle40 = new MapSession();
        idle40.setLastAccessedTime(Instant.now().minus(Duration.ofMinutes(40)));
        idle40.setMaxInactiveInterval(Duration.ofMinutes(180));
        assertFalse(idle40.isExpired(), "180분이면 아직 살아 있다");
        idle40.setMaxInactiveInterval(Duration.ofMinutes(30));
        assertTrue(idle40.isExpired(), "30분으로 줄이면 40분 쉰 세션은 만료");
    }
}
