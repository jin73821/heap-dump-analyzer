package com.heapdump.analyzer.service;

import com.heapdump.analyzer.model.entity.User;
import com.heapdump.analyzer.repository.AiChatMessageRepository;
import com.heapdump.analyzer.repository.AiChatSessionRepository;
import com.heapdump.analyzer.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 보안 조치 S2-008 (2026-12-13) — 최근 비밀번호 5개(지금 것 포함) 재사용 금지 + 사용자명 포함 금지.
 * 종전엔 지금 비밀번호와 같은지만 봐서 A→B→A 로 돌아갈 수 있었다. 실제 bcrypt(강도 4)로 확인한다.
 */
class PasswordReuseTest {

    private final BCryptPasswordEncoder enc = new BCryptPasswordEncoder(4);
    private UserService svc;
    private User u;

    @BeforeEach
    void setUp() {
        UserRepository repo = mock(UserRepository.class);
        svc = new UserService(repo, enc, mock(MemoHistoryService.class),
                mock(AiChatSessionRepository.class), mock(AiChatMessageRepository.class));
        u = new User();
        u.setId(1L);
        u.setUsername("alice");
        u.setRole(User.Role.USER);
        u.setPassword(enc.encode("Pass#0001"));
        u.setCreatedAt(LocalDateTime.now().minusDays(1));
        when(repo.findByUsername("alice")).thenReturn(Optional.of(u));
        when(repo.findById(1L)).thenReturn(Optional.of(u));
        when(repo.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    /** 지금 비밀번호 current 에서 next 로 본인 변경. */
    private void change(String current, String next) {
        svc.changeOwnPassword("alice", current, next);
    }

    @Test
    @DisplayName("A→B→A 는 거부, 최근 5개를 지나면 다시 쓸 수 있다")
    void recentFiveCannotBeReused() {
        change("Pass#0001", "Pass#0002");
        IllegalArgumentException back = assertThrows(IllegalArgumentException.class, () -> change("Pass#0002", "Pass#0001"));
        assertTrue(back.getMessage().contains("최근"), back.getMessage());

        change("Pass#0002", "Pass#0003");
        change("Pass#0003", "Pass#0004");
        change("Pass#0004", "Pass#0005");
        // 지금 5, 이력 4·3·2·1 — 1 은 아직 최근 5개 안
        assertThrows(IllegalArgumentException.class, () -> change("Pass#0005", "Pass#0001"));
        change("Pass#0005", "Pass#0006");
        // 지금 6, 이력 5·4·3·2 — 1 은 밀려났다
        assertDoesNotThrow(() -> change("Pass#0006", "Pass#0001"));
        assertEquals(4, u.getPasswordHistory().split("\n").length, "이력은 지금 것 빼고 4개만 남는다");
    }

    @Test
    @DisplayName("지금 비밀번호와 같으면 종전 문구 그대로")
    void sameAsCurrentKeepsMessage() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> change("Pass#0001", "Pass#0001"));
        assertTrue(e.getMessage().contains("현재 비밀번호와 달라야"), e.getMessage());
    }

    @Test
    @DisplayName("관리자 '비밀번호 수정'·초기화 뒤 새 비밀번호도 이력을 본다")
    void adminAndResetPathsUseHistory() {
        change("Pass#0001", "Pass#0002");
        assertThrows(IllegalArgumentException.class, () -> svc.resetPassword(1L, "Pass#0001"));
        svc.resetPassword(1L, "Pass#0003");

        u.setPasswordChangeRequired(Boolean.TRUE);
        assertThrows(IllegalArgumentException.class, () -> svc.setNewPasswordAfterReset("alice", "Pass#0002"));
        assertDoesNotThrow(() -> svc.setNewPasswordAfterReset("alice", "Pass#0004"));
    }

    @Test
    @DisplayName("사용자명이 든 비밀번호는 대소문자 없이 거부 — 계정 생성·신청·변경 공통")
    void usernameInPasswordRejected() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> change("Pass#0001", "xALICEx#12"));
        assertTrue(e.getMessage().contains("사용자명"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> UserService.validatePassword("bob#Pass12", "Bob"));
        assertDoesNotThrow(() -> UserService.validatePassword("Ab#Pass12", "ab"), "2자 이하 사용자명은 검사하지 않는다");
    }
}
