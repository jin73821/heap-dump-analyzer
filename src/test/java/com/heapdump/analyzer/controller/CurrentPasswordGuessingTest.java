package com.heapdump.analyzer.controller;

import com.heapdump.analyzer.repository.LoginHistoryRepository;
import com.heapdump.analyzer.service.CurrentPasswordGuard;
import com.heapdump.analyzer.service.CurrentPasswordMismatchException;
import com.heapdump.analyzer.service.EndedSessionRegistry;
import com.heapdump.analyzer.service.MemoHistoryService;
import com.heapdump.analyzer.service.PasswordPolicyConfigService;
import com.heapdump.analyzer.service.UserService;
import com.heapdump.analyzer.service.UserSessionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 로그인한 세션에서 현재 비밀번호를 대입하면 5번째 실패에서 세션을 끊는다 (보안 조치 S2-010).
 *
 * <p>고정하는 계약: ① 비밀번호 변경·OTP 초기화가 횟수를 함께 쓴다 ② 끊긴 뒤에는 맞는 비밀번호도 비교하지 않는다
 * ③ 비밀번호 불일치가 아닌 실패는 세지도, 앞선 횟수를 지우지도 않는다 ④ 성공하면 0부터 ⑤ 동시에 보내도 5번까지만 비교한다.
 */
class CurrentPasswordGuessingTest {

    private final UserService users = Mockito.mock(UserService.class);
    private final EndedSessionRegistry ended = new EndedSessionRegistry();
    private final CurrentPasswordGuard guard = new CurrentPasswordGuard();
    private final MockHttpSession session = new MockHttpSession(null, "cur");
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(new AccountController(users, Mockito.mock(MemoHistoryService.class),
                        Mockito.mock(PasswordPolicyConfigService.class), Mockito.mock(LoginHistoryRepository.class),
                        Mockito.mock(UserSessionService.class), guard, ended))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        Mockito.doThrow(new CurrentPasswordMismatchException("현재 비밀번호가 일치하지 않습니다."))
                .when(users).changeOwnPassword(any(), eq("wrong"), any());
        Mockito.doThrow(new CurrentPasswordMismatchException("현재 비밀번호가 일치하지 않습니다."))
                .when(users).resetOwnOtp(any(), eq("wrong"));
        Mockito.doThrow(new IllegalArgumentException("현재 비밀번호를 입력하세요."))
                .when(users).changeOwnPassword(any(), eq(""), any());
    }

    private ResultActions change(String current) throws Exception {
        return send("/api/account/password",
                "{\"currentPassword\":\"" + current + "\",\"newPassword\":\"N3w!pass\",\"confirmPassword\":\"N3w!pass\"}");
    }

    private ResultActions resetOtp(String current) throws Exception {
        return send("/api/account/otp-reset", "{\"currentPassword\":\"" + current + "\"}");
    }

    private ResultActions send(String url, String json) throws Exception {
        return mvc.perform(post(url).session(session).contentType(MediaType.APPLICATION_JSON).content(json)
                .principal(new UsernamePasswordAuthenticationToken("alice", null, List.of())));
    }

    @Test
    @DisplayName("두 API 를 섞어 5번 틀리면 401 + 이유, 세션 무효화")
    void fifthFailureEndsSession() throws Exception {
        change("wrong").andExpect(status().isBadRequest()).andExpect(jsonPath("$.error", containsString("4번 더")));
        resetOtp("wrong").andExpect(status().isBadRequest()).andExpect(jsonPath("$.error", containsString("3번 더")));
        change("wrong").andExpect(status().isBadRequest());
        resetOtp("wrong").andExpect(status().isBadRequest()).andExpect(jsonPath("$.error", containsString("1번 더")));
        assertFalse(session.isInvalid());

        change("wrong").andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("SESSION_EXPIRED"))
                .andExpect(jsonPath("$.ended").value("pwcheck"));
        assertTrue(session.isInvalid());
        assertEquals("pwcheck", ended.codeOf("cur"));
    }

    @Test
    @DisplayName("한도에 닿은 세션 ID 로 온 요청은 비밀번호가 맞아도 비교하지 않고 끊는다")
    void blockedSessionNeverCompares() throws Exception {
        for (int i = 0; i < CurrentPasswordGuard.MAX_FAILURES; i++) guard.begin("cur");
        change("right").andExpect(status().isUnauthorized());
        Mockito.verifyNoInteractions(users);
    }

    @Test
    @DisplayName("빈 값 같은 다른 실패는 세지 않고 앞선 횟수도 지우지 않는다. 성공하면 0부터")
    void otherFailuresNeitherCountNorReset() throws Exception {
        for (int i = 0; i < 3; i++) change("wrong");
        for (int i = 0; i < 10; i++) change("").andExpect(status().isBadRequest());
        assertEquals(2, guard.remaining("cur"));

        change("right").andExpect(status().isOk());
        assertEquals(CurrentPasswordGuard.MAX_FAILURES, guard.remaining("cur"));
    }

    @Test
    @DisplayName("동시에 시작한 시도도 5번까지만 비교를 허락한다")
    void concurrentAttemptsAreCapped() throws Exception {
        AtomicInteger allowed = new AtomicInteger();
        Thread[] ts = new Thread[40];
        for (int i = 0; i < ts.length; i++) {
            ts[i] = new Thread(() -> { if (guard.begin("s")) allowed.incrementAndGet(); });
            ts[i].start();
        }
        for (Thread t : ts) t.join();
        assertEquals(CurrentPasswordGuard.MAX_FAILURES, allowed.get());
    }
}
