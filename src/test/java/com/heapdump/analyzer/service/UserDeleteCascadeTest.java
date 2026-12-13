package com.heapdump.analyzer.service;

import com.heapdump.analyzer.model.entity.User;
import com.heapdump.analyzer.repository.AiChatMessageRepository;
import com.heapdump.analyzer.repository.AiChatSessionRepository;
import com.heapdump.analyzer.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 사용자 삭제에 딸린 정리 (보안 조치 S2-011, 2026-12-13).
 *
 * <p>AI 채팅·메모 이력은 username 으로만 묶여 있어(외래 키 없음) 계정만 지우면 같은 이름으로 다시 만든 계정이 물려받았다.
 * 고정하는 계약: ① 채팅 메시지 → 채팅 세션 → 메모 이력 → 계정 순으로 지운다(메시지는 세션 id 로 찾으므로 먼저)
 * ② 지운 건수를 돌려준다 ③ 기본 관리자(admin)는 아무것도 지우지 않고 거부한다.
 */
class UserDeleteCascadeTest {

    private UserRepository users;
    private MemoHistoryService memo;
    private AiChatSessionRepository sessions;
    private AiChatMessageRepository messages;
    private UserService svc;

    @BeforeEach
    void setUp() {
        users = mock(UserRepository.class);
        memo = mock(MemoHistoryService.class);
        sessions = mock(AiChatSessionRepository.class);
        messages = mock(AiChatMessageRepository.class);
        svc = new UserService(users, mock(PasswordEncoder.class), memo, sessions, messages);
    }

    private void exists(long id, String username) {
        User u = new User();
        u.setId(id);
        u.setUsername(username);
        u.setRole(User.Role.USER);
        when(users.findById(id)).thenReturn(Optional.of(u));
    }

    @Test
    @DisplayName("채팅 메시지 → 채팅 세션 → 메모 이력 → 계정 순으로 지우고 건수를 돌려준다")
    void deletesChatsAndMemoHistoryThenUser() {
        exists(7L, "bob");
        when(messages.deleteAllByUsername("bob")).thenReturn(12);
        when(sessions.deleteAllByUsername("bob")).thenReturn(3);
        when(memo.deleteAllOfDeletedUser("bob")).thenReturn(5);

        UserService.DeletedUserData removed = svc.deleteUser(7L);

        assertEquals(3, removed.chatSessions());
        assertEquals(12, removed.chatMessages());
        assertEquals(5, removed.memoHistory());
        InOrder order = inOrder(messages, sessions, memo, users);
        order.verify(messages).deleteAllByUsername("bob");
        order.verify(sessions).deleteAllByUsername("bob");
        order.verify(memo).deleteAllOfDeletedUser("bob");
        order.verify(users).deleteById(7L);
    }

    @Test
    @DisplayName("기본 관리자(admin)는 거부하고 채팅·메모 이력도 건드리지 않는다")
    void defaultAdminUntouched() {
        exists(1L, "admin");

        assertThrows(IllegalArgumentException.class, () -> svc.deleteUser(1L));

        verifyNoInteractions(messages, sessions, memo);
        verify(users, never()).deleteById(anyLong());
    }

    @Test
    @DisplayName("없는 사용자는 거부하고 아무것도 지우지 않는다")
    void missingUser() {
        when(users.findById(9L)).thenReturn(Optional.empty());

        assertThrows(IllegalArgumentException.class, () -> svc.deleteUser(9L));

        verify(messages, never()).deleteAllByUsername(anyString());
        verify(sessions, never()).deleteAllByUsername(anyString());
        verify(memo, never()).deleteAllOfDeletedUser(anyString());
    }
}
