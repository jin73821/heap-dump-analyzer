package com.heapdump.analyzer.controller;

import com.heapdump.analyzer.util.PublicErrors;
import com.heapdump.analyzer.model.entity.LoginHistory;
import com.heapdump.analyzer.model.entity.User;
import com.heapdump.analyzer.repository.LoginHistoryRepository;
import com.heapdump.analyzer.service.UserService;
import com.heapdump.analyzer.service.UserSessionService.TerminateResult;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;

import jakarta.persistence.criteria.Predicate;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Controller
@PreAuthorize("hasRole('ADMIN')")
public class AdminController {

    private static final org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(AdminController.class);

    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 일괄 세션 종료 1회 상한 — 화면은 활성 세션 목록 안에서만 고르므로 정상 사용에서는 닿지 않는다 */
    private static final int MAX_BULK_TERMINATE = 500;

    /** 감사 로깅용 수행자 식별 (LeakRuleAdminController 컨벤션) */
    private static String who(org.springframework.security.core.Authentication auth) {
        return auth != null ? auth.getName() : "unknown";
    }

    /**
     * 실패 감사 로그의 사유 — 검증 실패(IllegalArgumentException)는 서비스가 만든 안내 문구라 그대로(한 줄로) 남기고,
     * 그 밖의 예외는 클래스명만 남긴다. DB 예외 메시지에는 SQL·바인딩 값(비밀번호 해시 등)이 섞일 수 있다.
     */
    /**
     * 화면에 보여 줄 프록시 헤더 요약 — 값은 클라이언트가 지어낼 수 있으므로 IP 에 쓰이는 문자(숫자·영문 a-f·{@code . : , [ ]}·공백)만
     * 남기고 120자로 자른다. 헤더가 없으면 "없음".
     */
    static String forwardedSummary(HttpServletRequest request) {
        for (String h : new String[]{"X-Forwarded-For", "X-Real-IP", "Proxy-Client-IP", "WL-Proxy-Client-IP"}) {
            String v = request.getHeader(h);
            if (v == null || v.isBlank()) continue;
            String clean = v.replaceAll("[^0-9A-Fa-f.:,\\[\\] ]", "?").trim();
            if (clean.length() > 120) clean = clean.substring(0, 120) + "…";
            return h + ": " + clean;
        }
        return "없음";
    }

    private static String failReason(Exception e) {
        return e instanceof IllegalArgumentException
                ? com.heapdump.analyzer.util.AuthUtil.logSafe(e.getMessage())
                : e.getClass().getSimpleName();
    }

    private final UserService userService;
    private final LoginHistoryRepository loginHistoryRepository;
    private final JdbcTemplate jdbcTemplate;
    private final com.heapdump.analyzer.service.PasswordPolicyConfigService passwordPolicy;
    private final com.heapdump.analyzer.service.TwoFactorConfigService twoFactorConfig;
    private final com.heapdump.analyzer.service.AccountLockPolicyConfigService accountLockPolicy;
    private final com.heapdump.analyzer.service.ClientIpConfigService clientIpConfig;
    private final com.heapdump.analyzer.service.ConcurrentLoginConfigService concurrentLoginConfig;
    private final com.heapdump.analyzer.service.UserSessionService userSessions;

    public AdminController(UserService userService,
                           LoginHistoryRepository loginHistoryRepository,
                           JdbcTemplate jdbcTemplate,
                           com.heapdump.analyzer.service.PasswordPolicyConfigService passwordPolicy,
                           com.heapdump.analyzer.service.TwoFactorConfigService twoFactorConfig,
                           com.heapdump.analyzer.service.AccountLockPolicyConfigService accountLockPolicy,
                           com.heapdump.analyzer.service.ClientIpConfigService clientIpConfig,
                           com.heapdump.analyzer.service.ConcurrentLoginConfigService concurrentLoginConfig,
                           com.heapdump.analyzer.service.UserSessionService userSessions) {
        this.userService = userService;
        this.loginHistoryRepository = loginHistoryRepository;
        this.jdbcTemplate = jdbcTemplate;
        this.passwordPolicy = passwordPolicy;
        this.twoFactorConfig = twoFactorConfig;
        this.accountLockPolicy = accountLockPolicy;
        this.clientIpConfig = clientIpConfig;
        this.concurrentLoginConfig = concurrentLoginConfig;
        this.userSessions = userSessions;
    }

    /**
     * 계정 변경 뒤 대상 사용자의 로그인 세션을 끊는다(보안 조치 S2-002). 세션에 저장된 권한은 요청마다 다시 읽히지 않으므로
     * 끊지 않으면 비활성·삭제·강등된 사용자가 유휴 만료까지 옛 권한으로 계속 쓴다.
     * {@code keepCurrentIfSelf} 면 관리자가 자기 계정의 비밀번호·OTP 를 바꾼 경우 지금 세션은 남긴다.
     * 응답에 끊은 세션 수({@code sessionsTerminated}, 실패 시 -1)를 싣고, 실패면 화면에 띄울 {@code sessionWarning} 을 더한다
     * (보안 조치 S6-004) — 계정 변경은 이미 저장됐으므로 {@code success} 는 그대로다.
     */
    private void endSessions(String target, String reason, boolean keepCurrentIfSelf,
                             HttpServletRequest request, org.springframework.security.core.Authentication auth,
                             Map<String, Object> result) {
        boolean self = auth != null && target != null && target.equals(auth.getName());
        String keep = (keepCurrentIfSelf && self) ? currentSessionId(request) : null;
        int terminated = userSessions.terminateAllFor(target, keep, reason, who(auth));
        result.put("sessionsTerminated", terminated);
        if (terminated < 0) {
            result.put("sessionWarning", "계정 변경은 저장됐지만 '" + target + "' 사용자의 열린 접속을 끊지 못했습니다. "
                    + "끊을 때까지 이전 권한으로 계속 쓸 수 있으니 '현재 접속' 탭에서 직접 종료하세요.");
        }
    }

    @GetMapping("/admin/users")
    public String usersPage(org.springframework.ui.Model model, jakarta.servlet.http.HttpServletRequest request) {
        // 사용자 행은 /api/admin/users 로 JS 가 채운다 (서버 렌더 th:each 제거 — 필터 정합성)
        // 설정 탭(2차인증 / 비밀번호 만료 — General 에서 이동)용 모델
        model.addAttribute("twoFactorMode", twoFactorConfig.getTwoFactorMode());
        model.addAttribute("twoFactorAdminPolicy", twoFactorConfig.getTwoFactorAdminPolicy());
        model.addAttribute("ssoEndpointUrl", twoFactorConfig.getSsoEndpointUrl());
        model.addAttribute("ssoClientId", twoFactorConfig.getSsoClientId());
        model.addAttribute("ssoRedirectUri", twoFactorConfig.getSsoRedirectUri());
        model.addAttribute("ssoClientSecretSet", twoFactorConfig.isSsoClientSecretSet());
        model.addAttribute("passwordExpiryDays", passwordPolicy.getPasswordExpiryDays());
        model.addAttribute("passwordExpiryAdminExempt", passwordPolicy.isAdminExempt());
        model.addAttribute("accountLockoutEnabled", accountLockPolicy.isEnabled());
        model.addAttribute("accountLockoutThreshold", accountLockPolicy.getThreshold());
        model.addAttribute("accountLockoutAdminExempt", accountLockPolicy.isAdminExempt());
        model.addAttribute("concurrentLoginLimit", concurrentLoginConfig.isEnabled());
        // 클라이언트 IP 카드 — 프록시 IP 사용 ON/OFF + 지금 이 요청이 어떻게 보이는지(관리자가 프록시 주소를 알아내는 단서)
        model.addAttribute("proxyIpEnabled", clientIpConfig.isProxyEnabled());
        model.addAttribute("proxyIpAddresses", clientIpConfig.getProxyAddresses());
        model.addAttribute("clientIpRemote", request.getRemoteAddr());
        model.addAttribute("clientIpForwarded", forwardedSummary(request));
        model.addAttribute("clientIpResolved", com.heapdump.analyzer.util.ClientIp.resolve(request));
        return "admin/users";
    }

    @GetMapping("/api/admin/users")
    @ResponseBody
    public ResponseEntity<List<Map<String, Object>>> listUsers() {
        List<Map<String, Object>> result = new ArrayList<>();
        Map<String, Object[]> lastLogins = lastSuccessfulLogins();
        for (User u : userService.findAll()) {
            Map<String, Object> m = new HashMap<>();
            m.put("id", u.getId());
            m.put("username", u.getUsername());
            m.put("displayName", u.getDisplayName());
            m.put("role", u.getRole().name());
            m.put("enabled", u.isEnabled());
            m.put("createdAt", u.getCreatedAt() != null
                    ? u.getCreatedAt().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")) : null);
            m.put("locked", u.isAccountLocked());
            m.put("lockedAt", u.getLockedAt() != null
                    ? u.getLockedAt().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")) : null);
            m.put("otpEnrolled", u.getOtpSecret() != null && !u.getOtpSecret().isEmpty());
            m.put("otpFailCount", u.getOtpFailCount());
            m.put("passwordFailCount", u.getPasswordFailCount());
            // 잠금 사유 — null 은 비밀번호 잠금 도입 이전의 잠금이므로 OTP 로 해석
            m.put("lockReason", u.isAccountLocked()
                    ? (u.getLockReason() != null ? u.getLockReason() : User.LOCK_REASON_OTP)
                    : null);
            // 비밀번호 만료 정책 상태 (정책 비활성/예외면 null·false)
            m.put("passwordExpired", passwordPolicy.isExpired(u));
            Long daysLeft = passwordPolicy.daysUntilExpiry(u);
            m.put("passwordExpiresInDays", daysLeft);   // 음수=만료됨, null=판정 불가
            java.time.LocalDateTime pExpiresAt = passwordPolicy.expiresAt(u);
            m.put("passwordExpiresAt", pExpiresAt != null
                    ? pExpiresAt.format(DateTimeFormatter.ofPattern("yyyy-MM-dd")) : null);
            m.put("passwordChangeRequired", u.isPasswordChangeRequiredFlag());   // 관리자 '비밀번호 초기화' 뒤 변경 대기
            m.put("passwordChangedAt", u.getPasswordChangedAt() != null
                    ? u.getPasswordChangedAt().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")) : null);
            // 최근 접속 = 마지막 로그인 성공(login_history). 기록이 없으면 null — 화면은 '기록 없음'
            Object[] last = lastLogins.get(u.getUsername());
            LocalDateTime lastAt = last != null ? toLocalDateTime(last[1]) : null;
            m.put("lastLoginAt", lastAt != null ? lastAt.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")) : null);
            m.put("lastLoginIp", lastAt != null && last[2] != null ? String.valueOf(last[2]) : null);
            result.add(m);
        }
        return ResponseEntity.ok(result);
    }

    /**
     * 사용자명 → [username, login_at, ip]. 조회 실패는 목록 전체를 막지 않는다(최근 접속만 비워서 보여준다).
     */
    Map<String, Object[]> lastSuccessfulLogins() {
        Map<String, Object[]> out = new HashMap<>();
        try {
            for (Object[] row : loginHistoryRepository.findLastSuccessfulLogins()) {
                if (row == null || row.length < 3 || row[0] == null) continue;
                out.putIfAbsent(String.valueOf(row[0]), row);   // 같은 시각 중복 행은 첫 행만
            }
        } catch (Exception e) {
            logger.warn("[Admin] 최근 접속 집계 실패 — 사용자 목록은 최근 접속 없이 표시: {}", e.getMessage());
        }
        return out;
    }

    /** 네이티브 쿼리의 DATETIME 은 드라이버·Hibernate 버전에 따라 Timestamp 또는 LocalDateTime 으로 온다. */
    static LocalDateTime toLocalDateTime(Object v) {
        if (v == null) return null;
        if (v instanceof LocalDateTime) return (LocalDateTime) v;
        if (v instanceof java.sql.Timestamp) return ((java.sql.Timestamp) v).toLocalDateTime();
        if (v instanceof java.time.OffsetDateTime) return ((java.time.OffsetDateTime) v).toLocalDateTime();
        if (v instanceof java.util.Date) return LocalDateTime.ofInstant(((java.util.Date) v).toInstant(), ZoneId.systemDefault());
        return null;
    }

    @PostMapping("/api/admin/users")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> createUser(@RequestBody Map<String, String> body,
                                                          org.springframework.security.core.Authentication auth) {
        Map<String, Object> result = new HashMap<>();
        try {
            String username = body.get("username");
            String password = body.get("password");
            String displayName = body.get("displayName");
            String roleStr = body.getOrDefault("role", "USER");
            User.Role role = User.Role.valueOf(roleStr);

            User user = userService.createUser(username, password, displayName, role);
            // 비밀번호는 남기지 않는다. username 은 서비스가 형식 검증을 마친 값
            logger.info("[User] action=create target={} id={} role={} by={}",
                    com.heapdump.analyzer.util.AuthUtil.logSafe(username), user.getId(), role, who(auth));
            result.put("success", true);
            result.put("userId", user.getId());
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            logger.warn("[User] action=create FAILED target={} by={} — {}",
                    com.heapdump.analyzer.util.AuthUtil.logSafe(body.get("username")), who(auth), failReason(e));
            result.put("success", false);
            result.put("message", PublicErrors.only(logger, "요청을 처리하지 못했습니다", e));
            return ResponseEntity.badRequest().body(result);
        }
    }

    @PutMapping("/api/admin/users/{id}")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> updateUser(@PathVariable Long id,
                                                          @RequestBody Map<String, String> body,
                                                          HttpServletRequest request,
                                                          org.springframework.security.core.Authentication auth) {
        Map<String, Object> result = new HashMap<>();
        try {
            String displayName = body.get("displayName");
            User.Role role = body.containsKey("role") ? User.Role.valueOf(body.get("role")) : null;
            Boolean enabled = body.containsKey("enabled") ? Boolean.valueOf(body.get("enabled")) : null;

            // 변경 전 값은 먼저 원시값으로 잡는다 — open-in-view 로 같은 엔티티가 update 에서 바뀐다
            User before = userService.findById(id).orElse(null);
            String target = before != null ? before.getUsername() : String.valueOf(id);
            Object roleBefore = before != null ? before.getRole() : null;
            Object enabledBefore = before != null ? before.isEnabled() : null;
            String nameBefore = before != null ? before.getDisplayName() : null;

            User after = userService.updateUser(id, displayName, role, enabled);
            // 표시 이름은 자유 입력이라 바뀌었는지만 남긴다
            logger.info("[User] action=update target={} role={}->{} enabled={}->{} displayNameChanged={} by={}",
                    target, roleBefore, after != null ? after.getRole() : role,
                    enabledBefore, after != null ? (Object) after.isEnabled() : enabled,   // (Object) — boolean/Boolean 삼항은 null 언박싱 NPE
                    displayName != null && !displayName.equals(nameBefore), who(auth));
            // 역할이 바뀌었거나 비활성화됐으면 그 사용자의 세션을 모두 끊는다 — 세션의 옛 권한이 남지 않게(S2-002).
            // 자기 역할을 바꾼 관리자도 지금 세션까지 끊어 다시 로그인하게 한다(강등 뒤 남은 세션으로 되올리는 것 방지)
            if (after != null) {
                boolean roleChanged = roleBefore != null && roleBefore != after.getRole();
                boolean disabled = Boolean.TRUE.equals(enabledBefore) && !after.isEnabled();
                if (roleChanged || disabled) {
                    endSessions(after.getUsername(), disabled ? "disabled" : "role-change", false, request, auth, result);
                }
            }
            result.put("success", true);
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            logger.warn("[User] action=update FAILED id={} by={} — {}", id, who(auth), failReason(e));
            result.put("success", false);
            result.put("message", PublicErrors.only(logger, "요청을 처리하지 못했습니다", e));
            return ResponseEntity.badRequest().body(result);
        }
    }

    /** 비밀번호 수정 — 관리자가 새 비밀번호를 직접 정한다(강제 변경 없음, '초기화' 표시도 해제). */
    @PostMapping("/api/admin/users/{id}/reset-password")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> resetPassword(@PathVariable Long id,
                                                             @RequestBody Map<String, String> body,
                                                             HttpServletRequest request,
                                                             org.springframework.security.core.Authentication auth) {
        Map<String, Object> result = new HashMap<>();
        try {
            String newPassword = body.get("password");
            userService.resetPassword(id, newPassword);
            String target = userService.findById(id).map(User::getUsername).orElse(String.valueOf(id));
            logger.info("[User] action=password-set target={} by={}", target, who(auth));
            // 옛 비밀번호로 열린 세션(탈취 의심 포함)을 끊는다(S2-002)
            endSessions(target, "password-set", true, request, auth, result);
            result.put("success", true);
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            logger.warn("[User] action=password-set FAILED id={} by={} — {}", id, who(auth), failReason(e));
            result.put("success", false);
            result.put("message", PublicErrors.only(logger, "요청을 처리하지 못했습니다", e));
            return ResponseEntity.badRequest().body(result);
        }
    }

    /**
     * 비밀번호 초기화 (2026-11-27) — 비밀번호는 그대로 두고 '새 비밀번호를 직접 정해야 함' 표시만 남긴다.
     * 다음 로그인 때 강제 변경 모달(새 + 확인), 접속 중이면 배너 모달(현재 + 새 + 확인)이 뜬다.
     */
    @PostMapping("/api/admin/users/{id}/require-password-change")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> requirePasswordChange(@PathVariable Long id,
                                                                     HttpServletRequest request,
                                                                     org.springframework.security.core.Authentication auth) {
        Map<String, Object> result = new HashMap<>();
        try {
            User user = userService.requirePasswordChange(id);
            logger.info("[User] action=password-reset-required target={} by={}", user.getUsername(), who(auth));
            // 접속 중 모달은 화면 쪽 차단일 뿐이라 세션을 끊어 다음 요청부터 로그인 게이트(새 비밀번호 설정)를 타게 한다(S2-002)
            endSessions(user.getUsername(), "password-reset-required", true, request, auth, result);
            result.put("success", true);
            result.put("username", user.getUsername());
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            logger.warn("[User] action=password-reset-required FAILED id={} by={} — {}", id, who(auth), failReason(e));
            result.put("success", false);
            result.put("message", PublicErrors.only(logger, "요청을 처리하지 못했습니다", e));
            return ResponseEntity.badRequest().body(result);
        }
    }

    /** 반복 실패 잠금 해제 (OTP·비밀번호 공통 — 두 카운트 모두 리셋) */
    @PostMapping("/api/admin/users/{id}/unlock")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> unlockUser(@PathVariable Long id,
                                                          org.springframework.security.core.Authentication auth) {
        Map<String, Object> result = new HashMap<>();
        try {
            User user = userService.unlockUser(id);
            logger.info("[User] action=unlock target={} by={}", user.getUsername(), who(auth));
            result.put("success", true);
            result.put("username", user.getUsername());
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            logger.warn("[User] action=unlock FAILED id={} by={} — {}", id, who(auth), failReason(e));
            result.put("success", false);
            result.put("message", PublicErrors.only(logger, "요청을 처리하지 못했습니다", e));
            return ResponseEntity.badRequest().body(result);
        }
    }

    /** OTP seed 초기화 — 대상 사용자는 다음 로그인 시 Seed 재등록 */
    @PostMapping("/api/admin/users/{id}/otp-reset")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> resetOtp(@PathVariable Long id,
                                                        HttpServletRequest request,
                                                        org.springframework.security.core.Authentication auth) {
        Map<String, Object> result = new HashMap<>();
        try {
            User user = userService.resetOtp(id);
            logger.info("[User] action=otp-reset target={} by={}", user.getUsername(), who(auth));
            endSessions(user.getUsername(), "otp-reset", true, request, auth, result);   // S2-002
            result.put("success", true);
            result.put("username", user.getUsername());
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            logger.warn("[User] action=otp-reset FAILED id={} by={} — {}", id, who(auth), failReason(e));
            result.put("success", false);
            result.put("message", PublicErrors.only(logger, "요청을 처리하지 못했습니다", e));
            return ResponseEntity.badRequest().body(result);
        }
    }

    @DeleteMapping("/api/admin/users/{id}")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> deleteUser(@PathVariable Long id,
                                                          HttpServletRequest request,
                                                          org.springframework.security.core.Authentication auth) {
        Map<String, Object> result = new HashMap<>();
        try {
            // 지운 뒤에는 이름을 알 수 없으므로 먼저 잡는다
            String target = userService.findById(id).map(User::getUsername).orElse(String.valueOf(id));
            UserService.DeletedUserData removed = userService.deleteUser(id);
            logger.info("[User] action=delete target={} id={} chatSessions={} chatMessages={} memoHistory={} by={}",
                    target, id, removed.chatSessions(), removed.chatMessages(), removed.memoHistory(), who(auth));
            endSessions(target, "delete", false, request, auth, result);   // S2-002
            result.put("success", true);
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            logger.warn("[User] action=delete FAILED id={} by={} — {}", id, who(auth), failReason(e));
            result.put("success", false);
            result.put("message", PublicErrors.only(logger, "요청을 처리하지 못했습니다", e));
            return ResponseEntity.badRequest().body(result);
        }
    }

    @GetMapping("/api/admin/login-history")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> loginHistory(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String status) {

        int safeSize = Math.min(Math.max(size, 1), 200);
        Pageable pageable = PageRequest.of(Math.max(page, 0), safeSize,
                Sort.by(Sort.Direction.DESC, "loginAt"));

        Specification<LoginHistory> spec = (root, cq, cb) -> {
            List<Predicate> ps = new ArrayList<>();
            if (q != null && !q.trim().isEmpty()) {
                String like = "%" + q.trim().toLowerCase() + "%";
                ps.add(cb.or(
                        cb.like(cb.lower(root.get("username")), like),
                        cb.like(cb.lower(root.get("ip")), like)
                ));
            }
            if (status != null && !status.isEmpty()) {
                try {
                    ps.add(cb.equal(root.get("status"), LoginHistory.Status.valueOf(status)));
                } catch (IllegalArgumentException e) {
                    logger.debug("[Admin] 알 수 없는 로그인 이력 상태 필터 무시: {}", status);
                }
            }
            return ps.isEmpty() ? null : cb.and(ps.toArray(new Predicate[0]));
        };

        Page<LoginHistory> result = loginHistoryRepository.findAll(spec, pageable);

        List<Map<String, Object>> items = new ArrayList<>();
        for (LoginHistory h : result.getContent()) {
            Map<String, Object> m = new HashMap<>();
            m.put("id", h.getId());
            m.put("username", h.getUsername());
            m.put("loginAt", h.getLoginAt() != null ? h.getLoginAt().format(DT_FMT) : null);
            m.put("ip", h.getIp());
            m.put("userAgent", h.getUserAgent());
            m.put("status", h.getStatus() != null ? h.getStatus().name() : null);
            m.put("failureReason", h.getFailureReason());
            items.add(m);
        }

        Map<String, Object> body = new HashMap<>();
        body.put("items", items);
        body.put("page", result.getNumber());
        body.put("size", result.getSize());
        body.put("totalElements", result.getTotalElements());
        body.put("totalPages", result.getTotalPages());
        return ResponseEntity.ok(body);
    }

    @GetMapping("/api/admin/active-sessions")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> activeSessions(HttpServletRequest request) {
        String currentSessionId = (request.getSession(false) != null) ? request.getSession(false).getId() : null;

        // SPRING_SESSION + login_history(가장 최근 SUCCESS) + users 조인
        // login_history는 session_id 단위로 1행 가정, 다중 매칭 시 최신 1건만 사용
        String sql =
                "SELECT s.PRIMARY_ID, s.SESSION_ID, s.PRINCIPAL_NAME, s.CREATION_TIME, s.LAST_ACCESS_TIME, " +
                "       s.MAX_INACTIVE_INTERVAL, s.EXPIRY_TIME, " +
                "       u.display_name AS DISPLAY_NAME, u.role AS ROLE_NAME, " +
                "       (SELECT lh.ip FROM login_history lh WHERE lh.session_id = s.SESSION_ID " +
                "          AND lh.status = 'SUCCESS' ORDER BY lh.login_at DESC LIMIT 1) AS IP, " +
                "       (SELECT lh.user_agent FROM login_history lh WHERE lh.session_id = s.SESSION_ID " +
                "          AND lh.status = 'SUCCESS' ORDER BY lh.login_at DESC LIMIT 1) AS USER_AGENT, " +
                "       (SELECT lh.login_at FROM login_history lh WHERE lh.session_id = s.SESSION_ID " +
                "          AND lh.status = 'SUCCESS' ORDER BY lh.login_at DESC LIMIT 1) AS LOGIN_AT " +
                "  FROM SPRING_SESSION s " +
                "  LEFT JOIN users u ON u.username = s.PRINCIPAL_NAME " +
                " WHERE s.PRINCIPAL_NAME IS NOT NULL " +
                "   AND s.EXPIRY_TIME > ? " +
                " ORDER BY s.LAST_ACCESS_TIME DESC";

        long now = System.currentTimeMillis();
        ZoneId zone = ZoneId.systemDefault();

        List<Map<String, Object>> items = jdbcTemplate.query(sql, (rs, rn) -> {
            Map<String, Object> m = new HashMap<>();
            String sid = rs.getString("SESSION_ID");
            // 세션 ID 는 그대로 쿠키가 되는 자격이라 응답에 싣지 않는다(S5-014) — 종료 요청은 PRIMARY_ID 로 받는다
            m.put("handle", rs.getString("PRIMARY_ID"));
            m.put("username", rs.getString("PRINCIPAL_NAME"));
            m.put("displayName", rs.getString("DISPLAY_NAME"));
            m.put("role", rs.getString("ROLE_NAME"));
            m.put("ip", rs.getString("IP"));
            m.put("userAgent", rs.getString("USER_AGENT"));

            long creation = rs.getLong("CREATION_TIME");
            long lastAccess = rs.getLong("LAST_ACCESS_TIME");
            long expiry = rs.getLong("EXPIRY_TIME");
            int maxInactive = rs.getInt("MAX_INACTIVE_INTERVAL");

            m.put("createdAt", LocalDateTime.ofInstant(Instant.ofEpochMilli(creation), zone).format(DT_FMT));
            m.put("lastAccessAt", LocalDateTime.ofInstant(Instant.ofEpochMilli(lastAccess), zone).format(DT_FMT));
            m.put("expiresAt", LocalDateTime.ofInstant(Instant.ofEpochMilli(expiry), zone).format(DT_FMT));
            m.put("maxInactiveSec", maxInactive);
            m.put("idleSec", Math.max(0, (now - lastAccess) / 1000));

            java.sql.Timestamp loginAt = rs.getTimestamp("LOGIN_AT");
            m.put("loginAt", loginAt != null
                    ? loginAt.toLocalDateTime().format(DT_FMT) : null);

            m.put("isCurrent", sid != null && sid.equals(currentSessionId));
            return m;
        }, now);

        Map<String, Object> body = new HashMap<>();
        body.put("items", items);
        body.put("totalElements", items.size());
        return ResponseEntity.ok(body);
    }

    @DeleteMapping("/api/admin/active-sessions/{handle}")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> terminateSession(@PathVariable String handle,
                                                                HttpServletRequest request,
                                                                org.springframework.security.core.Authentication auth) {
        Map<String, Object> result = new HashMap<>();
        try {
            TerminateResult outcome = userSessions.terminateByHandle(handle, currentSessionId(request), who(auth));
            if (outcome == TerminateResult.SELF) {
                result.put("success", false);
                result.put("message", "본인의 세션은 강제 종료할 수 없습니다.");
                return ResponseEntity.badRequest().body(result);
            }

            boolean deleted = outcome == TerminateResult.TERMINATED;
            result.put("success", deleted);
            if (!deleted) {
                result.put("message", "이미 만료되었거나 존재하지 않는 세션입니다.");
            }
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            logger.warn("[Session] action=terminate FAILED handle={} by={} — {}",
                    com.heapdump.analyzer.util.AuthUtil.logSafe(handle), who(auth), failReason(e));
            result.put("success", false);
            result.put("message", PublicErrors.only(logger, "요청을 처리하지 못했습니다", e));
            return ResponseEntity.badRequest().body(result);
        }
    }

    /**
     * 다중 선택 세션 종료. 본인 세션은 화면과 무관하게 여기서 건너뛴다(함정 2).
     * 한 건이 실패해도 나머지는 계속 종료하고 건수로 알린다 — {@code success} 는 실패가 없을 때만 true.
     */
    @PostMapping("/api/admin/active-sessions/terminate")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> terminateSessions(@RequestBody(required = false) Map<String, Object> body,
                                                                 HttpServletRequest request,
                                                                 org.springframework.security.core.Authentication auth) {
        Map<String, Object> result = new HashMap<>();
        Object raw = body == null ? null : body.get("handles");
        Set<String> ids = new LinkedHashSet<>();
        if (raw instanceof List) {
            for (Object o : (List<?>) raw) {
                if (o != null && !o.toString().isEmpty()) ids.add(o.toString());
            }
        }
        if (ids.isEmpty() || ids.size() > MAX_BULK_TERMINATE) {
            result.put("success", false);
            result.put("message", ids.isEmpty() ? "종료할 세션을 선택하세요."
                    : "한 번에 " + MAX_BULK_TERMINATE + "개까지 종료할 수 있습니다.");
            return ResponseEntity.badRequest().body(result);
        }

        String by = who(auth);
        String current = currentSessionId(request);
        int terminated = 0, alreadyGone = 0, skippedSelf = 0, failed = 0;
        for (String id : ids) {
            try {
                switch (userSessions.terminateByHandle(id, current, by)) {
                    case TERMINATED -> terminated++;
                    case SELF -> skippedSelf++;
                    default -> alreadyGone++;
                }
            } catch (Exception e) {
                failed++;
                logger.warn("[Session] action=terminate 실패 by={}: {}", by, e.getMessage());
            }
        }
        logger.info("[Session] action=bulk-terminate requested={} terminated={} alreadyGone={} skippedSelf={} failed={} by={}",
                ids.size(), terminated, alreadyGone, skippedSelf, failed, by);

        result.put("success", failed == 0);
        result.put("terminated", terminated);
        result.put("alreadyGone", alreadyGone);
        result.put("skippedSelf", skippedSelf);
        result.put("failed", failed);
        return ResponseEntity.ok(result);
    }

    private static String currentSessionId(HttpServletRequest request) {
        return request.getSession(false) != null ? request.getSession(false).getId() : null;
    }
}
