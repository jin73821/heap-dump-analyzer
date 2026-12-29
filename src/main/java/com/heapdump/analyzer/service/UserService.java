package com.heapdump.analyzer.service;

import com.heapdump.analyzer.model.entity.User;
import com.heapdump.analyzer.repository.AiChatMessageRepository;
import com.heapdump.analyzer.repository.AiChatSessionRepository;
import com.heapdump.analyzer.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import jakarta.annotation.PostConstruct;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class UserService {

    private static final Logger logger = LoggerFactory.getLogger(UserService.class);

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    /** 메모 덮어쓰기 직전 스냅샷 기록 — 의존은 단방향(MemoHistoryService 는 UserService 를 모른다). */
    private final MemoHistoryService memoHistory;
    /** 사용자 삭제 시 그 사용자의 AI 채팅을 함께 지운다(보안 조치 S2-011). */
    private final AiChatSessionRepository aiChatSessions;
    private final AiChatMessageRepository aiChatMessages;

    public UserService(UserRepository userRepository, PasswordEncoder passwordEncoder,
                       MemoHistoryService memoHistory,
                       AiChatSessionRepository aiChatSessions, AiChatMessageRepository aiChatMessages) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.memoHistory = memoHistory;
        this.aiChatSessions = aiChatSessions;
        this.aiChatMessages = aiChatMessages;
    }

    /** 자동 생성한 기본 관리자 비밀번호를 적는 파일 이름 — 데이터 디렉터리(settings.json 옆)에 권한 600 으로 만든다. */
    public static final String INITIAL_ADMIN_PASSWORD_FILE = "initial-admin-password.txt";

    /** 데이터 디렉터리 — 초기 비밀번호 파일 위치. 테스트가 생성자로 만들 때는 비어 있을 수 있다(그때는 기본 경로). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.heapdump.analyzer.config.HeapDumpConfig heapDumpConfig;

    /**
     * 기본 관리자(admin) 생성 — 새로 설치할 때만 돈다(보안 조치 S2-007, 2026-12-13).
     *
     * <ul>
     *   <li><b>첫 로그인 때 비밀번호를 바꾸게 한다</b> — {@code password_change_required} 를 켠다. 관리자 '비밀번호 초기화' 와 같은
     *       게이트(로그인 뒤 닫을 수 없는 변경 모달)를 그대로 쓴다. 환경변수로 정한 비밀번호도 같다.</li>
     *   <li><b>자동 생성한 비밀번호를 로그에 쓰지 않는다</b> — 종전엔 WARN 로그(권한 644)에 평문으로 남았다. 이제 데이터 디렉터리의
     *       {@value #INITIAL_ADMIN_PASSWORD_FILE}(권한 600)에만 쓰고 로그에는 그 경로만 남긴다. 파일을 못 쓰면 계정을 만들지 않는다 —
     *       아무도 모르는 비밀번호로 만들면 관리자 없이 남는다. 그때는 HEAP_ADMIN_DEFAULT_PASSWORD 를 주거나 권한을 고쳐 재기동한다.</li>
     *   <li>admin 이 비밀번호를 바꾼 뒤(표시가 꺼진 뒤) 기동하면 남은 파일을 지운다.</li>
     * </ul>
     */
    @PostConstruct
    public void initDefaultAdmin() {
        java.nio.file.Path pwFile = initialPasswordFile();
        if (userRepository.existsByUsername("admin")) {
            removeStaleInitialPasswordFile(pwFile);
            return;
        }
        String defaultPassword = System.getenv("HEAP_ADMIN_DEFAULT_PASSWORD");
        boolean generated = defaultPassword == null || defaultPassword.isEmpty();
        if (generated) {
            defaultPassword = UUID.randomUUID().toString();
            try {
                writeOwnerOnly(pwFile, "admin 초기 비밀번호 (첫 로그인 때 새 비밀번호로 바꿔야 합니다. 바꾼 뒤 재기동하면 이 파일은 지워집니다)\n"
                        + defaultPassword + "\n");
            } catch (Exception e) {
                logger.error("[UserService] 기본 관리자 계정을 만들지 않았습니다 — 초기 비밀번호 파일을 쓰지 못했습니다({}: {}). "
                        + "HEAP_ADMIN_DEFAULT_PASSWORD 환경변수를 주거나 디렉터리 권한을 고친 뒤 재기동하세요.",
                        pwFile, e.toString());
                return;
            }
        }
        User admin = new User();
        admin.setUsername("admin");
        admin.setPassword(passwordEncoder.encode(defaultPassword));
        admin.setDisplayName("관리자");
        admin.setRole(User.Role.ADMIN);
        admin.setEnabled(true);
        admin.setPasswordChangeRequired(Boolean.TRUE);   // 첫 로그인 때 새 비밀번호를 정하게 한다
        userRepository.save(admin);
        if (generated) {
            logger.warn("[UserService] 기본 관리자 계정 생성: admin — 자동 생성한 초기 비밀번호는 {} (권한 600)에 있습니다. "
                    + "로그인하면 새 비밀번호를 정해야 합니다.", pwFile);
        } else {
            logger.info("[UserService] 기본 관리자 계정 생성: admin (HEAP_ADMIN_DEFAULT_PASSWORD) — 첫 로그인 때 새 비밀번호를 정해야 합니다.");
        }
    }

    private java.nio.file.Path initialPasswordFile() {
        String dir = heapDumpConfig != null ? heapDumpConfig.getDataDirectory() : "/opt/genspark/webapp_dump/data/heapdumps/data";
        return java.nio.file.Path.of(dir, INITIAL_ADMIN_PASSWORD_FILE);
    }

    /** 처음부터 권한 600 으로 만든다(만든 뒤 권한을 줄이면 그 사이에 읽힐 수 있다). POSIX 가 아니면 기본 권한. */
    static void writeOwnerOnly(java.nio.file.Path file, String content) throws java.io.IOException {
        java.nio.file.Files.createDirectories(file.getParent());
        java.nio.file.Files.deleteIfExists(file);
        try {
            java.nio.file.Files.createFile(file, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
        } catch (UnsupportedOperationException e) {
            logger.debug("[UserService] POSIX 권한을 지원하지 않는 파일 시스템 — 기본 권한으로 만든다: {}", e.toString());
            java.nio.file.Files.createFile(file);
        }
        java.nio.file.Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    /** admin 이 초기 비밀번호를 바꿨으면(표시가 꺼졌으면) 남은 파일을 지운다. */
    private void removeStaleInitialPasswordFile(java.nio.file.Path pwFile) {
        try {
            if (!java.nio.file.Files.exists(pwFile)) return;
            boolean stillInitial = userRepository.findByUsername("admin")
                    .map(User::isPasswordChangeRequiredFlag).orElse(false);
            if (!stillInitial) {
                java.nio.file.Files.delete(pwFile);
                logger.info("[UserService] admin 이 비밀번호를 바꿔 초기 비밀번호 파일을 지웠습니다: {}", pwFile);
            }
        } catch (Exception e) {
            logger.warn("[UserService] 초기 비밀번호 파일 정리 실패 — 직접 지우세요: {} ({})", pwFile, e.toString());
        }
    }

    public List<User> findAll() {
        return userRepository.findAll();
    }

    public Optional<User> findById(Long id) {
        return userRepository.findById(id);
    }

    public Optional<User> findByUsername(String username) {
        return userRepository.findByUsername(username);
    }

    public static void validatePassword(String password) {
        if (password == null || password.length() < 8) {
            throw new IllegalArgumentException("비밀번호는 최소 8자 이상이어야 합니다.");
        }
        if (!password.matches(".*[A-Za-z].*")) {
            throw new IllegalArgumentException("비밀번호는 영문자를 포함해야 합니다.");
        }
        if (!password.matches(".*[0-9].*")) {
            throw new IllegalArgumentException("비밀번호는 숫자를 포함해야 합니다.");
        }
        if (!password.matches(".*[!@#$%^&*()_+\\-=\\[\\]{};':\"\\\\|,.<>/?].*")) {
            throw new IllegalArgumentException("비밀번호는 특수문자를 포함해야 합니다.");
        }
    }

    /**
     * 복잡도 검사 + 사용자명 포함 금지(보안 조치 S2-008). 사용자명이 3자 이상이면 대소문자를 가리지 않고 비밀번호 안에 들어 있으면 거부한다.
     * 계정을 만들거나 비밀번호를 정하는 경로는 모두 이것을 쓴다(1인자 판은 사용자명을 모르는 곳의 복잡도 검사만).
     */
    public static void validatePassword(String password, String username) {
        validatePassword(password);
        if (username != null && username.length() >= 3
                && password.toLowerCase(java.util.Locale.ROOT).contains(username.toLowerCase(java.util.Locale.ROOT))) {
            throw new IllegalArgumentException("비밀번호에 사용자명을 넣을 수 없습니다.");
        }
    }

    /** 다시 쓸 수 없는 최근 비밀번호 개수 — 지금 비밀번호 포함(보안 조치 S2-008). */
    public static final int PASSWORD_REUSE_LIMIT = 5;

    /** 지금 비밀번호 또는 최근 이력과 같으면 거부한다. 지금 비밀번호와 같을 때는 호출자가 정한 문구를 쓴다. */
    private void checkNotReused(User user, String newPassword, String sameAsCurrentMessage) {
        if (passwordEncoder.matches(newPassword, user.getPassword())) {
            throw new IllegalArgumentException(sameAsCurrentMessage);
        }
        for (String old : historyOf(user)) {
            if (passwordEncoder.matches(newPassword, old)) {
                throw new IllegalArgumentException("최근에 사용한 비밀번호는 다시 쓸 수 없습니다(최근 "
                        + PASSWORD_REUSE_LIMIT + "개).");
            }
        }
    }

    private static List<String> historyOf(User user) {
        String h = user.getPasswordHistory();
        if (h == null || h.isBlank()) return List.of();
        List<String> out = new java.util.ArrayList<>();
        for (String line : h.split("\n")) {
            if (!line.isBlank()) out.add(line.trim());
        }
        return out;
    }

    /** 새 해시를 넣고, 지금 해시는 이력 맨 앞으로 옮긴다(최근 {@link #PASSWORD_REUSE_LIMIT}-1 개만 남긴다). */
    private static void applyNewPassword(User user, String encodedNew) {
        List<String> next = new java.util.ArrayList<>();
        if (user.getPassword() != null && !user.getPassword().isEmpty()) next.add(user.getPassword());
        for (String old : historyOf(user)) {
            if (next.size() >= PASSWORD_REUSE_LIMIT - 1) break;
            if (!next.contains(old)) next.add(old);
        }
        user.setPasswordHistory(next.isEmpty() ? null : String.join("\n", next));
        user.setPassword(encodedNew);
    }

    public static void validateUsername(String username) {
        if (username == null || username.trim().isEmpty()) {
            throw new IllegalArgumentException("사용자명을 입력하세요.");
        }
        if (username.length() < 3 || username.length() > 50) {
            throw new IllegalArgumentException("사용자명은 3~50자 사이여야 합니다.");
        }
        if (!username.matches("^[A-Za-z0-9_.-]+$")) {
            throw new IllegalArgumentException("사용자명은 영문/숫자/_/-/. 만 사용할 수 있습니다.");
        }
    }

    public User createUser(String username, String password, String displayName, User.Role role) {
        validateUsername(username);
        if (userRepository.existsByUsername(username)) {
            throw new IllegalArgumentException("이미 존재하는 사용자명입니다: " + username);
        }
        validatePassword(password, username);
        User user = new User();
        user.setUsername(username);
        user.setPassword(passwordEncoder.encode(password));
        user.setDisplayName(displayName);
        user.setRole(role);
        user.setEnabled(true);
        return userRepository.save(user);
    }

    /** 이미 BCrypt 인코딩된 비밀번호로 사용자 생성. 계정 신청 승인 흐름에서 사용. */
    public User createUserWithEncodedPassword(String username, String encodedPassword,
                                              String displayName, User.Role role) {
        validateUsername(username);
        if (userRepository.existsByUsername(username)) {
            throw new IllegalArgumentException("이미 존재하는 사용자명입니다: " + username);
        }
        if (encodedPassword == null || encodedPassword.isEmpty()) {
            throw new IllegalArgumentException("비밀번호가 비어 있습니다.");
        }
        User user = new User();
        user.setUsername(username);
        user.setPassword(encodedPassword);
        user.setDisplayName(displayName);
        user.setRole(role);
        user.setEnabled(true);
        return userRepository.save(user);
    }

    public boolean existsByUsername(String username) {
        return userRepository.existsByUsername(username);
    }

    public User updateUser(Long id, String displayName, User.Role role, Boolean enabled) {
        User user = userRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("사용자를 찾을 수 없습니다: " + id));
        if (displayName != null) user.setDisplayName(displayName);
        if (role != null) user.setRole(role);
        // ADMIN 역할 계정은 비활성화 불가
        User.Role effectiveRole = (role != null) ? role : user.getRole();
        if (enabled != null) {
            if (!enabled && effectiveRole == User.Role.ADMIN) {
                throw new IllegalArgumentException("관리자 계정은 비활성화할 수 없습니다.");
            }
            user.setEnabled(enabled);
        }
        return userRepository.save(user);
    }

    public void resetPassword(Long id, String newPassword) {
        User user = userRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("사용자를 찾을 수 없습니다: " + id));
        validatePassword(newPassword, user.getUsername());
        // 관리자가 정해도 사용자의 최근 비밀번호로 되돌리지 못한다(S2-008)
        checkNotReused(user, newPassword, "새 비밀번호는 지금 비밀번호와 달라야 합니다.");
        applyNewPassword(user, passwordEncoder.encode(newPassword));
        user.setPasswordChangedAt(LocalDateTime.now());   // 관리자 초기화 → 만료 카운트 리셋
        user.setPasswordFailCount(0);                     // 새 비밀번호 → 반복 실패 누적도 리셋
        user.setPasswordChangeRequired(null);             // 관리자가 비밀번호를 정했다 → '초기화' 표시 해제
        userRepository.save(user);
    }

    /**
     * 관리자 '비밀번호 초기화' (2026-11-27) — 비밀번호는 바꾸지 않고 '새 비밀번호를 직접 정해야 함' 표시만 남긴다.
     * 사용자는 기존 비밀번호(·OTP)로 로그인한 뒤 강제 변경 모달에서 새 비밀번호를 정한다.
     * 비밀번호를 잊은 사용자는 관리자가 '비밀번호 수정'({@link #resetPassword})으로 직접 정한다.
     */
    public User requirePasswordChange(Long id) {
        User user = userRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("사용자를 찾을 수 없습니다: " + id));
        user.setPasswordChangeRequired(Boolean.TRUE);
        return userRepository.save(user);
    }

    /**
     * 초기화 표시가 있는 계정이 로그인 직후 강제 변경 모달에서 새 비밀번호를 정한다 — 현재 비밀번호는 묻지 않는다
     * (방금 1차·OTP 인증을 통과한 부분 인증 세션에서만 호출된다, {@code PasswordChangeController}).
     * 표시가 없으면 거부한다 — 이 경로가 현재 비밀번호 확인을 건너뛰는 우회로가 되지 않게.
     */
    public void setNewPasswordAfterReset(String username, String newPassword) {
        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new IllegalArgumentException("사용자를 찾을 수 없습니다."));
        if (!user.isPasswordChangeRequiredFlag()) {
            throw new IllegalArgumentException("비밀번호 초기화 상태가 아닙니다. 다시 로그인하세요.");
        }
        validatePassword(newPassword, username);
        checkNotReused(user, newPassword, "새 비밀번호는 기존 비밀번호와 달라야 합니다.");
        applyNewPassword(user, passwordEncoder.encode(newPassword));
        user.setPasswordChangedAt(LocalDateTime.now());
        user.setPasswordFailCount(0);
        user.setPasswordChangeRequired(null);
        userRepository.save(user);
        logger.info("[UserService] 비밀번호 변경 (초기화 후 첫 로그인): {}", username);
    }

    /** 초기화 표시 여부 — 배너 상태 폴링이 접속 중인 사용자에게 변경 모달을 띄울 때 쓴다. */
    public boolean isPasswordChangeRequired(String username) {
        return userRepository.findByUsername(username).map(User::isPasswordChangeRequiredFlag).orElse(false);
    }

    /** 사용자 삭제에 딸려 지운 건수 — 감사 로그용. */
    public record DeletedUserData(int chatSessions, int chatMessages, int memoHistory) { }

    /**
     * 사용자 삭제 — 그 사용자의 AI 채팅(세션·메시지)과 메모 이력도 함께 지운다(보안 조치 S2-011, 2026-12-13).
     * 채팅·메모 이력은 username 으로만 묶여 있어(외래 키 없음) 남겨 두면 같은 이름으로 다시 만든 계정이 그대로 물려받았다.
     * 한 트랜잭션이라 중간에 실패하면 계정도 남는다. 로그인 이력·민감정보 탐지 이력은 감사 기록이라 지우지 않는다.
     */
    @Transactional
    public DeletedUserData deleteUser(Long id) {
        User user = userRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("사용자를 찾을 수 없습니다: " + id));
        if ("admin".equals(user.getUsername())) {
            throw new IllegalArgumentException("기본 관리자 계정은 삭제할 수 없습니다.");
        }
        String username = user.getUsername();
        int messages = aiChatMessages.deleteAllByUsername(username);   // 메시지 먼저 — 세션 id 로 찾는다
        int sessions = aiChatSessions.deleteAllByUsername(username);
        int memos = memoHistory.deleteAllOfDeletedUser(username);
        userRepository.deleteById(id);
        return new DeletedUserData(sessions, messages, memos);
    }

    // ── 계정 잠금 관리 (OTP 반복 실패 / 비밀번호 반복 실패 공통) ────

    /**
     * 잠긴 계정 해제. 사유(OTP·비밀번호)와 무관하게 두 실패 카운트를 모두 리셋한다 —
     * 한쪽만 리셋하면 해제 직후 남은 카운트 때문에 한두 번 만에 다시 잠긴다.
     */
    public User unlockUser(Long id) {
        User user = userRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("사용자를 찾을 수 없습니다: " + id));
        user.setAccountLocked(false);
        user.setLockedAt(null);
        user.setLockReason(null);
        user.setOtpFailCount(0);
        user.setPasswordFailCount(0);
        return userRepository.save(user);
    }

    /** OTP seed 초기화 — 다음 로그인 시 Seed 등록 페이지로 재진입 */
    public User resetOtp(Long id) {
        User user = userRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("사용자를 찾을 수 없습니다: " + id));
        user.setOtpSecret(null);
        user.setOtpEnrolledAt(null);
        user.setOtpLastUsedStep(null);
        user.setOtpFailCount(0);
        return userRepository.save(user);
    }

    // ── 자기서비스 (My Account 페이지) ─────────────────────────────

    /** 본인 비밀번호 변경: 현재 PW 검증 + 복잡도 검증 + 동일 PW 차단. */
    public void changeOwnPassword(String username, String currentPassword, String newPassword) {
        if (currentPassword == null || currentPassword.isEmpty()) {
            throw new IllegalArgumentException("현재 비밀번호를 입력하세요.");
        }
        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new IllegalArgumentException("사용자를 찾을 수 없습니다."));
        if (!passwordEncoder.matches(currentPassword, user.getPassword())) {
            throw new CurrentPasswordMismatchException("현재 비밀번호가 일치하지 않습니다.");
        }
        validatePassword(newPassword, username);
        checkNotReused(user, newPassword, "새 비밀번호는 현재 비밀번호와 달라야 합니다.");
        applyNewPassword(user, passwordEncoder.encode(newPassword));
        user.setPasswordChangedAt(LocalDateTime.now());   // 만료 카운트 리셋 (강제 변경 포함)
        user.setPasswordFailCount(0);                     // 새 비밀번호 → 반복 실패 누적도 리셋
        user.setPasswordChangeRequired(null);             // 관리자 '초기화' 표시도 해제 (접속 중 배너 모달 경로)
        userRepository.save(user);
        logger.info("[UserService] 비밀번호 변경 (self): {}", username);
    }

    /**
     * 본인 OTP 초기화 (자기서비스): 현재 비밀번호 검증 후 OTP 등록 정보 삭제.
     * 다음 로그인 시 Seed 등록 화면으로 재진입. 세션 탈취 시 무단 재등록을 막기 위해 현재 PW 확인.
     */
    public void resetOwnOtp(String username, String currentPassword) {
        if (currentPassword == null || currentPassword.isEmpty()) {
            throw new IllegalArgumentException("현재 비밀번호를 입력하세요.");
        }
        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new IllegalArgumentException("사용자를 찾을 수 없습니다."));
        if (!passwordEncoder.matches(currentPassword, user.getPassword())) {
            throw new CurrentPasswordMismatchException("현재 비밀번호가 일치하지 않습니다.");
        }
        if (user.getOtpSecret() == null || user.getOtpSecret().isEmpty()) {
            throw new IllegalArgumentException("등록된 OTP가 없습니다.");
        }
        user.setOtpSecret(null);
        user.setOtpEnrolledAt(null);
        user.setOtpLastUsedStep(null);
        user.setOtpFailCount(0);
        userRepository.save(user);
        logger.info("[UserService] OTP 초기화 (self): {}", username);
    }

    private static final int MEMO_MAX_BYTES = 10 * 1024 * 1024; // 10 MB (UTF-8 byte 기준)

    public Optional<User> getOwnMemo(String username) {
        return userRepository.findByUsername(username);
    }

    public LocalDateTime saveMemo(String username, String text) {
        return saveMemoInternal(username, text, MemoHistoryService.REASON_SAVE);
    }

    /**
     * 메모 저장 공통 경로. <b>덮어쓰기 직전 내용을 이력에 남긴 뒤</b> 새 값을 기록한다.
     * 이력 기록이 실패해도 저장 자체는 진행한다 — 이력은 안전망이지 저장의 전제가 아니다.
     */
    private LocalDateTime saveMemoInternal(String username, String text, String reason) {
        String memo = text == null ? "" : text;
        if (memo.getBytes(StandardCharsets.UTF_8).length > MEMO_MAX_BYTES) {
            throw new IllegalArgumentException("메모는 최대 10MB까지 저장할 수 있습니다.");
        }
        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new IllegalArgumentException("사용자를 찾을 수 없습니다."));

        String previous = user.getMemo();
        if (!memo.equals(previous == null ? "" : previous)) {
            recordHistorySafely(username, previous, reason);
        }

        user.setMemo(memo.isEmpty() ? null : memo);
        LocalDateTime now = memo.isEmpty() ? null : LocalDateTime.now();
        user.setMemoUpdatedAt(now);
        userRepository.save(user);
        return now;
    }

    public void clearMemo(String username) {
        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new IllegalArgumentException("사용자를 찾을 수 없습니다."));
        recordHistorySafely(username, user.getMemo(), MemoHistoryService.REASON_CLEAR);
        user.setMemo(null);
        user.setMemoUpdatedAt(null);
        userRepository.save(user);
    }

    /**
     * 이력 스냅샷을 특정 시점 내용으로 되돌린다.
     * 되돌리기 직전의 현재 내용도 이력에 남으므로 <b>복원 자체를 다시 취소</b>할 수 있다.
     *
     * @return 복원된 본문과 저장 시각
     */
    public RestoredMemo restoreMemo(String username, Long historyId) {
        String text = memoHistory.require(username, historyId).getMemo();
        String value = text == null ? "" : text;
        LocalDateTime updatedAt = saveMemoInternal(username, value, MemoHistoryService.REASON_RESTORE);
        logger.info("[UserService] 메모 이력 복원 — user={}, historyId={}, bytes={}",
                username, historyId, value.getBytes(StandardCharsets.UTF_8).length);
        return new RestoredMemo(value, updatedAt);
    }

    /** 복원 결과 — 컨트롤러가 본문을 그대로 화면에 반영할 수 있도록 함께 돌려준다. */
    public record RestoredMemo(String memo, LocalDateTime memoUpdatedAt) { }

    private void recordHistorySafely(String username, String previous, String reason) {
        try {
            memoHistory.record(username, previous, reason);
        } catch (Exception e) {
            // 이력 실패로 사용자의 저장을 막지 않는다 (안전망 < 본 기능)
            logger.error("[UserService] 메모 이력 기록 실패 — user={}, reason={}, err={}: {}",
                    username, reason, e.getClass().getSimpleName(), e.getMessage());
        }
    }

    /** 메모장 폰트 설정 — 계정별 영속화(브라우저 localStorage 가 아닌 DB). 화이트리스트 검증.
     *  키 목록은 memo.js {@code Memo.FONT_KEYS}·common.css {@code [data-memo-font]} 규칙과 같아야 한다(MemoFontSourceTest). */
    public static final java.util.Set<String> ALLOWED_MEMO_FONTS =
            java.util.Set.of("d2coding", "jb+nanum", "nanum", "system");

    /**
     * 화면에 내려줄 메모장 폰트 키 — 저장값이 없거나 목록 밖이면 d2coding.
     * 두 메모 화면은 이 값을 렌더 시점에 textarea 의 {@code data-memo-font}·선택 상자·글꼴 preload 로 내려준다.
     * 스크립트로 나중에 적용하면 다른 글꼴로 한 번 그렸다가 바꿔 그려 글자가 흔들린다 (FRONTEND.md 함정 111).
     */
    public static String memoFontOf(User user) {
        String v = (user == null) ? null : user.getMemoFont();
        return (v != null && ALLOWED_MEMO_FONTS.contains(v)) ? v : "d2coding";
    }

    public void saveMemoFont(String username, String font) {
        String f = (font == null || font.isBlank()) ? "d2coding" : font.trim();
        if (!ALLOWED_MEMO_FONTS.contains(f)) {
            throw new IllegalArgumentException("지원하지 않는 폰트입니다: " + f);
        }
        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new IllegalArgumentException("사용자를 찾을 수 없습니다."));
        user.setMemoFont(f);
        userRepository.save(user);
    }

    /**
     * 메모장 자동 저장 토글 — 계정별 영속화. 본문/새창 어느 쪽에서 바꿔도 같은 값을 공유한다.
     * null(미설정) 은 기본 ON 으로 해석하므로 저장은 항상 명시적 true/false 로 기록.
     */
    public void saveMemoAutosave(String username, boolean autosave) {
        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new IllegalArgumentException("사용자를 찾을 수 없습니다."));
        user.setMemoAutosave(autosave);
        userRepository.save(user);
    }

    /**
     * 화면 소개 모달이 있는 화면 — 화면 키(템플릿 {@code data-intro-page}·API {@code page})와 계정 열을 잇는 단일 출처.
     * 화면을 더하면 여기 한 줄 + {@code User} 열 하나 + {@code fragments/page-intro.html} 의 장 조각을 넣는다.
     */
    public enum IntroPage {
        CORE("core", User::getCoreIntroHiddenAt, User::setCoreIntroHiddenAt),
        GCLOG("gclog", User::getGclogIntroHiddenAt, User::setGclogIntroHiddenAt),
        THREADDUMP("threaddump", User::getThreaddumpIntroHiddenAt, User::setThreaddumpIntroHiddenAt),
        SOSREPORT("sosreport", User::getSosreportIntroHiddenAt, User::setSosreportIntroHiddenAt);

        private final String key;
        private final java.util.function.Function<User, LocalDateTime> getter;
        private final java.util.function.BiConsumer<User, LocalDateTime> setter;

        IntroPage(String key, java.util.function.Function<User, LocalDateTime> getter,
                  java.util.function.BiConsumer<User, LocalDateTime> setter) {
            this.key = key;
            this.getter = getter;
            this.setter = setter;
        }

        public String key() { return key; }

        /** 화면 키 → 값. 모르는 키·null 은 빈 값(호출부가 400 으로 답한다). */
        public static Optional<IntroPage> ofKey(String key) {
            for (IntroPage p : values()) {
                if (p.key.equals(key)) return Optional.of(p);
            }
            return Optional.empty();
        }
    }

    /**
     * 화면 소개 모달 '더 이상 보지 않기' — 계정별 영속화(브라우저가 아닌 DB). 숨김은 시각을 남기고, 해제는 null 로 되돌린다.
     * 값이 이미 같으면 저장하지 않는다(도움말 버튼으로 다시 열어 그대로 닫는 경우).
     */
    public void saveIntroHidden(String username, IntroPage page, boolean hidden) {
        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new IllegalArgumentException("사용자를 찾을 수 없습니다."));
        if (isIntroHidden(user, page) == hidden) return;
        page.setter.accept(user, hidden ? LocalDateTime.now() : null);
        userRepository.save(user);
    }

    /** 열의 null(미설정) → '띄운다' 해석을 한 곳에서만 수행. 계정을 모르면 숨긴 것으로 본다. */
    public static boolean isIntroHidden(User user, IntroPage page) {
        return user == null || page.getter.apply(user) != null;
    }

    /**
     * 목록 화면이 이 계정에 소개 모달을 띄울지. 계정이 없거나 조회에 실패하면 띄우지 않는다 —
     * 소개는 덤이라 이것 때문에 화면이 열리지 않으면 안 된다.
     */
    public boolean shouldShowIntro(String username, IntroPage page) {
        if (username == null) return false;
        try {
            return userRepository.findByUsername(username).map(u -> !isIntroHidden(u, page)).orElse(false);
        } catch (RuntimeException e) {
            logger.warn("[Account] 소개 모달 표시 여부 조회 실패 — 띄우지 않음: page={} {}", page.key(), e.getMessage());
            return false;
        }
    }

    /** memo_autosave 의 null(미설정) → 기본 ON 해석을 한 곳에서만 수행. */
    public static boolean isMemoAutosaveOn(User user) {
        return user == null || user.getMemoAutosave() == null || user.getMemoAutosave();
    }

    /**
     * My Account 레이아웃 — 계정별 영속화(브라우저 localStorage 가 아닌 DB, memoFont 와 동일 정책).
     * 화이트리스트 밖의 값은 저장하지 않는다 — 그대로 두면 CSS 클래스로 흘러간다.
     */
    private static final java.util.Set<String> ALLOWED_ACCOUNT_LAYOUTS = java.util.Set.of("stack", "split");

    /**
     * null/미지원 값 → 기본 'stack' 해석을 한 곳에서만 수행.
     * ⚠ {@code Set.of(...)} 는 {@code contains(null)} 에 NPE 를 던진다 — 컬럼이 아직 null 인
     * 기존 계정 전원이 /account 진입에서 500 을 맞는다. null 검사를 먼저 할 것.
     */
    public static String accountLayoutOf(User user) {
        String v = (user == null) ? null : user.getAccountLayout();
        return (v != null && ALLOWED_ACCOUNT_LAYOUTS.contains(v)) ? v : "stack";
    }

    public void saveAccountLayout(String username, String layout) {
        String v = (layout == null) ? "" : layout.trim();   // null 은 빈 문자열로 — Set.of 는 contains(null) 에 NPE
        if (!ALLOWED_ACCOUNT_LAYOUTS.contains(v)) {
            throw new IllegalArgumentException("지원하지 않는 레이아웃입니다: " + v);
        }
        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new IllegalArgumentException("사용자를 찾을 수 없습니다."));
        user.setAccountLayout(v);
        userRepository.save(user);
    }
}
