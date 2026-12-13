package com.heapdump.analyzer.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.model.entity.User;
import com.heapdump.analyzer.repository.AiChatMessageRepository;
import com.heapdump.analyzer.repository.AiChatSessionRepository;
import com.heapdump.analyzer.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 보안 조치 S2-007 (2026-12-13) — 새로 설치할 때 만드는 기본 관리자.
 * 자동 생성한 비밀번호를 로그에 남기지 않고 권한 600 파일에만 쓰며, 첫 로그인 때 바꾸게 한다.
 */
class DefaultAdminInitTest {

    @TempDir Path dataDir;

    private final UserRepository repo = mock(UserRepository.class);
    private final BCryptPasswordEncoder enc = new BCryptPasswordEncoder(4);
    private UserService svc;
    private ListAppender<ILoggingEvent> logs;

    @BeforeEach
    void setUp() throws Exception {
        svc = new UserService(repo, enc, mock(MemoHistoryService.class),
                mock(AiChatSessionRepository.class), mock(AiChatMessageRepository.class));
        HeapDumpConfig cfg = mock(HeapDumpConfig.class);
        when(cfg.getDataDirectory()).thenReturn(dataDir.toString());
        Field f = UserService.class.getDeclaredField("heapDumpConfig");
        f.setAccessible(true);
        f.set(svc, cfg);
        logs = new ListAppender<>();
        logs.start();
        ((Logger) LoggerFactory.getLogger(UserService.class)).addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        ((Logger) LoggerFactory.getLogger(UserService.class)).detachAppender(logs);
    }

    @Test
    @DisplayName("자동 생성: 비밀번호는 권한 600 파일에만, 로그에는 없음, 첫 로그인 변경 표시")
    void generatedPasswordGoesToOwnerOnlyFileNotLog() throws Exception {
        assumeTrue(System.getenv("HEAP_ADMIN_DEFAULT_PASSWORD") == null, "환경변수가 있으면 자동 생성 경로가 아니다");
        when(repo.existsByUsername("admin")).thenReturn(false);

        svc.initDefaultAdmin();

        ArgumentCaptor<User> saved = ArgumentCaptor.forClass(User.class);
        verify(repo).save(saved.capture());
        User admin = saved.getValue();
        assertTrue(admin.isPasswordChangeRequiredFlag(), "첫 로그인 때 새 비밀번호를 정하게 한다");
        assertEquals(User.Role.ADMIN, admin.getRole());

        Path file = dataDir.resolve(UserService.INITIAL_ADMIN_PASSWORD_FILE);
        List<String> lines = Files.readAllLines(file);
        String password = lines.get(1).trim();
        assertTrue(enc.matches(password, admin.getPassword()), "파일의 비밀번호로 로그인할 수 있어야 한다");
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));

        for (ILoggingEvent e : logs.list) {
            assertFalse(e.getFormattedMessage().contains(password), "로그에 비밀번호가 남았다: " + e.getFormattedMessage());
        }
        assertTrue(logs.list.stream().anyMatch(e -> e.getFormattedMessage().contains(file.toString())),
                "로그에는 파일 경로를 남긴다");
    }

    @Test
    @DisplayName("파일을 쓸 수 없으면 계정을 만들지 않는다 — 아무도 모르는 비밀번호의 관리자가 생기지 않게")
    void noAdminWhenFileCannotBeWritten() throws Exception {
        assumeTrue(System.getenv("HEAP_ADMIN_DEFAULT_PASSWORD") == null);
        when(repo.existsByUsername("admin")).thenReturn(false);
        // 데이터 디렉터리 자리에 일반 파일이 있어 그 아래에 쓸 수 없다
        Path blocker = dataDir.resolve("blocked");
        Files.writeString(blocker, "x");
        HeapDumpConfig cfg = mock(HeapDumpConfig.class);
        when(cfg.getDataDirectory()).thenReturn(blocker.toString());
        Field f = UserService.class.getDeclaredField("heapDumpConfig");
        f.setAccessible(true);
        f.set(svc, cfg);

        svc.initDefaultAdmin();

        verify(repo, never()).save(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("admin 이 비밀번호를 바꾼 뒤 기동하면 남은 파일을 지우고, 아직이면 둔다")
    void staleFileRemovedAfterChange() throws Exception {
        Path file = dataDir.resolve(UserService.INITIAL_ADMIN_PASSWORD_FILE);
        Files.writeString(file, "old");
        User admin = new User();
        admin.setUsername("admin");
        admin.setPasswordChangeRequired(Boolean.TRUE);
        when(repo.existsByUsername("admin")).thenReturn(true);
        when(repo.findByUsername("admin")).thenReturn(Optional.of(admin));

        svc.initDefaultAdmin();
        assertTrue(Files.exists(file), "아직 바꾸지 않았으면 둔다");

        admin.setPasswordChangeRequired(null);
        svc.initDefaultAdmin();
        assertFalse(Files.exists(file));
        verify(repo, never()).save(org.mockito.ArgumentMatchers.any());
    }
}
