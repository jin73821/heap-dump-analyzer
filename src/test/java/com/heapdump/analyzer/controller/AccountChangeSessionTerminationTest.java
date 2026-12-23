package com.heapdump.analyzer.controller;

import com.heapdump.analyzer.model.entity.User;
import com.heapdump.analyzer.repository.LoginHistoryRepository;
import com.heapdump.analyzer.service.AccountLockPolicyConfigService;
import com.heapdump.analyzer.service.ClientIpConfigService;
import com.heapdump.analyzer.service.MemoHistoryService;
import com.heapdump.analyzer.service.PasswordPolicyConfigService;
import com.heapdump.analyzer.service.TwoFactorConfigService;
import com.heapdump.analyzer.service.UserService;
import com.heapdump.analyzer.service.UserSessionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 계정 변경 시 세션 종료 (보안 조치 S2-002, 2026-12-13).
 *
 * <p>세션에 저장된 권한은 요청마다 다시 읽히지 않으므로, 계정을 바꾼 뒤 세션을 끊지 않으면 비활성·삭제·강등된 사용자가
 * 유휴 만료까지 옛 권한으로 계속 쓴다. 고정하는 계약:
 * ① 관리자: 역할 변경·비활성화·비밀번호 수정·비밀번호 초기화·OTP 초기화·삭제는 대상의 세션을 모두 끊는다
 * ② 표시 이름만 바꾸거나 활성화하는 것은 끊지 않는다 ③ 관리자가 자기 비밀번호·OTP 를 바꾸면 지금 세션은 남긴다,
 * 자기 역할을 바꾸면 지금 세션까지 끊는다 ④ 본인 비밀번호·OTP 변경은 지금 세션만 남기고 끊는다 ⑤ 변경이 실패하면 끊지 않는다.
 */
class AccountChangeSessionTerminationTest {

    private static UsernamePasswordAuthenticationToken auth(String name, String role) {
        return new UsernamePasswordAuthenticationToken(name, null, List.of(new SimpleGrantedAuthority("ROLE_" + role)));
    }

    private static User user(long id, String name, User.Role role, boolean enabled) {
        User u = new User();
        u.setId(id);
        u.setUsername(name);
        u.setRole(role);
        u.setEnabled(enabled);
        return u;
    }

    @Nested
    @DisplayName("관리자 계정 관리")
    class Admin {

        private UserService users;
        private UserSessionService sessions;
        private MockMvc mvc;
        private final MockHttpSession adminSession = new MockHttpSession(null, "admin-cur");

        @BeforeEach
        void setUp() {
            users = Mockito.mock(UserService.class);
            sessions = Mockito.mock(UserSessionService.class);
            mvc = MockMvcBuilders.standaloneSetup(new AdminController(users, Mockito.mock(LoginHistoryRepository.class),
                    Mockito.mock(JdbcTemplate.class), Mockito.mock(PasswordPolicyConfigService.class),
                    Mockito.mock(TwoFactorConfigService.class), Mockito.mock(AccountLockPolicyConfigService.class),
                    Mockito.mock(ClientIpConfigService.class),
                    Mockito.mock(com.heapdump.analyzer.service.ConcurrentLoginConfigService.class),
                    sessions)).build();
            Mockito.when(sessions.terminateAllFor(anyString(), any(), anyString(), anyString())).thenReturn(2);
        }

        private MockHttpServletRequestBuilder asAdmin(MockHttpServletRequestBuilder b) {
            return b.principal(auth("root", "ADMIN")).session(adminSession);
        }

        private void update(long id, User before, User after, String json) throws Exception {
            Mockito.when(users.findById(id)).thenReturn(Optional.of(before));
            Mockito.when(users.updateUser(eq(id), any(), any(), any())).thenReturn(after);
            mvc.perform(asAdmin(put("/api/admin/users/" + id)).contentType(MediaType.APPLICATION_JSON).content(json))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true));
        }

        @Test
        @DisplayName("역할 변경 → 대상 세션 전부 종료(reason=role-change)")
        void roleChange() throws Exception {
            update(2L, user(2, "bob", User.Role.ADMIN, true), user(2, "bob", User.Role.USER, true), "{\"role\":\"USER\"}");
            Mockito.verify(sessions).terminateAllFor(eq("bob"), isNull(), eq("role-change"), eq("root"));
        }

        @Test
        @DisplayName("비활성화 → 대상 세션 전부 종료(reason=disabled)")
        void disable() throws Exception {
            update(2L, user(2, "bob", User.Role.USER, true), user(2, "bob", User.Role.USER, false), "{\"enabled\":\"false\"}");
            Mockito.verify(sessions).terminateAllFor(eq("bob"), isNull(), eq("disabled"), eq("root"));
        }

        @Test
        @DisplayName("표시 이름만 바꾸거나 활성화하면 세션을 끊지 않는다")
        void nameOrEnableOnly() throws Exception {
            update(2L, user(2, "bob", User.Role.USER, true), user(2, "bob", User.Role.USER, true), "{\"displayName\":\"밥\"}");
            update(3L, user(3, "eve", User.Role.USER, false), user(3, "eve", User.Role.USER, true), "{\"enabled\":\"true\"}");
            Mockito.verify(sessions, Mockito.never()).terminateAllFor(anyString(), any(), anyString(), anyString());
        }

        @Test
        @DisplayName("관리자가 자기 역할을 바꾸면 지금 세션까지 끊는다(강등 뒤 남은 세션으로 되올리기 방지)")
        void selfRoleChangeEndsCurrentToo() throws Exception {
            update(1L, user(1, "root", User.Role.ADMIN, true), user(1, "root", User.Role.USER, true), "{\"role\":\"USER\"}");
            Mockito.verify(sessions).terminateAllFor(eq("root"), isNull(), eq("role-change"), eq("root"));
        }

        @Test
        @DisplayName("변경이 실패하면 세션을 끊지 않는다")
        void failedUpdateKeepsSessions() throws Exception {
            Mockito.when(users.findById(2L)).thenReturn(Optional.of(user(2, "bob", User.Role.ADMIN, true)));
            Mockito.when(users.updateUser(eq(2L), any(), any(), any())).thenThrow(new IllegalArgumentException("관리자 계정은 비활성화할 수 없습니다."));
            mvc.perform(asAdmin(put("/api/admin/users/2")).contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":\"false\"}"))
                    .andExpect(status().isBadRequest());
            Mockito.verify(sessions, Mockito.never()).terminateAllFor(anyString(), any(), anyString(), anyString());
        }

        @Test
        @DisplayName("S6-004: 세션을 끊지 못하면 success 는 그대로 두고 sessionWarning 으로 알린다")
        void terminationFailureIsReported() throws Exception {
            Mockito.when(sessions.terminateAllFor(anyString(), any(), anyString(), anyString())).thenReturn(-1);
            Mockito.when(users.resetOtp(2L)).thenReturn(user(2, "bob", User.Role.USER, true));
            mvc.perform(asAdmin(post("/api/admin/users/2/otp-reset")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.sessionsTerminated").value(-1))
                    .andExpect(jsonPath("$.sessionWarning").value(org.hamcrest.Matchers.containsString("'bob'")));
        }

        @Test
        @DisplayName("S6-017: 실패한 관리 작업도 수행자와 함께 로그에 남는다")
        void failuresAreLogged() throws Exception {
            var log = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(AdminController.class);
            var seen = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
            seen.start();
            log.addAppender(seen);
            try {
                var bad = new IllegalArgumentException("사용자를 찾을 수 없습니다.");
                Mockito.doThrow(bad).when(users).resetPassword(eq(9L), any());
                Mockito.when(users.requirePasswordChange(9L)).thenThrow(bad);
                Mockito.when(users.unlockUser(9L)).thenThrow(bad);
                Mockito.when(users.resetOtp(9L)).thenThrow(new IllegalStateException("jdbc:mariadb://내부주소"));
                Mockito.when(sessions.terminateByHandle(anyString(), any(), anyString())).thenThrow(new IllegalStateException("db"));
                mvc.perform(asAdmin(post("/api/admin/users/9/reset-password")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"Secret#123\"}")).andExpect(status().isBadRequest());
                for (String a : new String[]{"require-password-change", "unlock", "otp-reset"}) {
                    mvc.perform(asAdmin(post("/api/admin/users/9/" + a))).andExpect(status().isBadRequest());
                }
                mvc.perform(asAdmin(delete("/api/admin/active-sessions/h1"))).andExpect(status().isBadRequest());
            } finally {
                log.detachAppender(seen);
            }
            String all = seen.list.stream().map(e -> e.getFormattedMessage()).collect(java.util.stream.Collectors.joining("\n"));
            for (String a : new String[]{"password-set", "password-reset-required", "unlock", "otp-reset", "terminate"}) {
                org.junit.jupiter.api.Assertions.assertTrue(java.util.regex.Pattern.compile("action=" + a + " FAILED .*by=root").matcher(all).find(), a + "\n" + all);
            }
            org.junit.jupiter.api.Assertions.assertFalse(all.contains("Secret#123") || all.contains("jdbc:"), all);
        }

        @Test
        @DisplayName("비밀번호 수정: 남이면 전부, 자기 자신이면 지금 세션은 남긴다")
        void passwordSet() throws Exception {
            Mockito.when(users.findById(2L)).thenReturn(Optional.of(user(2, "bob", User.Role.USER, true)));
            mvc.perform(asAdmin(post("/api/admin/users/2/reset-password")).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"password\":\"x\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.sessionsTerminated").value(2));
            Mockito.verify(sessions).terminateAllFor(eq("bob"), isNull(), eq("password-set"), eq("root"));

            Mockito.when(users.findById(1L)).thenReturn(Optional.of(user(1, "root", User.Role.ADMIN, true)));
            mvc.perform(asAdmin(post("/api/admin/users/1/reset-password")).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"password\":\"x\"}"))
                    .andExpect(status().isOk());
            Mockito.verify(sessions).terminateAllFor(eq("root"), eq("admin-cur"), eq("password-set"), eq("root"));
        }

        @Test
        @DisplayName("비밀번호 초기화·OTP 초기화 → 대상 세션 종료")
        void resetRequiredAndOtp() throws Exception {
            User bob = user(2, "bob", User.Role.USER, true);
            Mockito.when(users.requirePasswordChange(2L)).thenReturn(bob);
            Mockito.when(users.resetOtp(2L)).thenReturn(bob);

            mvc.perform(asAdmin(post("/api/admin/users/2/require-password-change"))).andExpect(status().isOk());
            mvc.perform(asAdmin(post("/api/admin/users/2/otp-reset"))).andExpect(status().isOk());

            Mockito.verify(sessions).terminateAllFor(eq("bob"), isNull(), eq("password-reset-required"), eq("root"));
            Mockito.verify(sessions).terminateAllFor(eq("bob"), isNull(), eq("otp-reset"), eq("root"));
        }

        @Test
        @DisplayName("삭제 → 계정을 지운 뒤 세션 종료, 실패하면 끊지 않는다")
        void deleteUser() throws Exception {
            Mockito.when(users.findById(2L)).thenReturn(Optional.of(user(2, "bob", User.Role.USER, true)));
            Mockito.when(users.deleteUser(2L)).thenReturn(new UserService.DeletedUserData(1, 4, 2));

            mvc.perform(asAdmin(delete("/api/admin/users/2"))).andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true));

            InOrder order = Mockito.inOrder(users, sessions);
            order.verify(users).deleteUser(2L);
            order.verify(sessions).terminateAllFor(eq("bob"), isNull(), eq("delete"), eq("root"));

            Mockito.when(users.findById(1L)).thenReturn(Optional.of(user(1, "admin", User.Role.ADMIN, true)));
            Mockito.when(users.deleteUser(1L)).thenThrow(new IllegalArgumentException("기본 관리자 계정은 삭제할 수 없습니다."));
            mvc.perform(asAdmin(delete("/api/admin/users/1"))).andExpect(status().isBadRequest());
            Mockito.verify(sessions, Mockito.never()).terminateAllFor(eq("admin"), any(), anyString(), anyString());
        }
    }

    @Nested
    @DisplayName("본인 계정 화면")
    class Own {

        private UserService users;
        private UserSessionService sessions;
        private MockMvc mvc;
        private final MockHttpSession current = new MockHttpSession(null, "cur");

        @BeforeEach
        void setUp() {
            users = Mockito.mock(UserService.class);
            sessions = Mockito.mock(UserSessionService.class);
            mvc = MockMvcBuilders.standaloneSetup(new AccountController(users, Mockito.mock(MemoHistoryService.class),
                            Mockito.mock(PasswordPolicyConfigService.class), Mockito.mock(LoginHistoryRepository.class), sessions,
                            new com.heapdump.analyzer.service.CurrentPasswordGuard(), new com.heapdump.analyzer.service.EndedSessionRegistry()))
                    .setControllerAdvice(new GlobalExceptionHandler())
                    .build();
        }

        private MockHttpServletRequestBuilder asAlice(MockHttpServletRequestBuilder b) {
            return b.principal(auth("alice", "USER")).session(current).contentType(MediaType.APPLICATION_JSON);
        }

        @Test
        @DisplayName("비밀번호 변경 성공 → 지금 세션만 남기고 끊는다")
        void ownPassword() throws Exception {
            mvc.perform(asAlice(post("/api/account/password"))
                            .content("{\"currentPassword\":\"a\",\"newPassword\":\"b\",\"confirmPassword\":\"b\"}"))
                    .andExpect(status().isOk());
            Mockito.verify(sessions).terminateAllFor("alice", "cur", "own-password-change", "alice");
        }

        @Test
        @DisplayName("S6-004: 본인 변경 뒤 다른 접속을 끊지 못하면 sessionWarning 을 준다")
        void ownChangeReportsLeftSessions() throws Exception {
            Mockito.when(sessions.terminateAllFor(anyString(), any(), anyString(), anyString())).thenReturn(-1);
            mvc.perform(asAlice(post("/api/account/password"))
                            .content("{\"currentPassword\":\"a\",\"newPassword\":\"b\",\"confirmPassword\":\"b\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.sessionWarning").value(AccountController.OTHER_SESSIONS_LEFT));
        }

        @Test
        @DisplayName("비밀번호 변경 실패 → 끊지 않는다")
        void ownPasswordFailed() throws Exception {
            Mockito.doThrow(new IllegalArgumentException("현재 비밀번호가 올바르지 않습니다."))
                    .when(users).changeOwnPassword(anyString(), any(), any());
            mvc.perform(asAlice(post("/api/account/password"))
                            .content("{\"currentPassword\":\"x\",\"newPassword\":\"b\",\"confirmPassword\":\"b\"}"))
                    .andExpect(status().isBadRequest());
            Mockito.verifyNoInteractions(sessions);
        }

        @Test
        @DisplayName("OTP 초기화 성공 → 지금 세션만 남기고 끊는다")
        void ownOtp() throws Exception {
            mvc.perform(asAlice(post("/api/account/otp-reset")).content("{\"currentPassword\":\"a\"}"))
                    .andExpect(status().isOk());
            Mockito.verify(sessions).terminateAllFor("alice", "cur", "own-otp-reset", "alice");
        }
    }
}
