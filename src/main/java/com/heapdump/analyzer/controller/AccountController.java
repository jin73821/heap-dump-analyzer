package com.heapdump.analyzer.controller;

import com.heapdump.analyzer.model.entity.LoginHistory;
import com.heapdump.analyzer.model.entity.MemoHistory;
import com.heapdump.analyzer.model.entity.User;
import com.heapdump.analyzer.repository.LoginHistoryRepository;
import com.heapdump.analyzer.service.CurrentPasswordGuard;
import com.heapdump.analyzer.service.CurrentPasswordMismatchException;
import com.heapdump.analyzer.service.EndedSessionRegistry;
import com.heapdump.analyzer.service.MemoHistoryService;
import com.heapdump.analyzer.service.UserService;
import com.heapdump.analyzer.util.AuthUtil;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * /account — 본인 계정 자기서비스 페이지 (계정 정보 / 비밀번호 변경 / 개인 메모장).
 * 모든 mutation 은 Principal.getName() 으로 본인 username 을 확정해
 * 다른 사용자의 데이터에 접근할 수 있는 경로를 차단한다.
 */
@Controller
public class AccountController {

    private static final Logger logger = LoggerFactory.getLogger(AccountController.class);
    private static final DateTimeFormatter LOGIN_AT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final UserService userService;
    private final MemoHistoryService memoHistoryService;
    private final com.heapdump.analyzer.service.PasswordPolicyConfigService passwordPolicy;
    private final LoginHistoryRepository loginHistoryRepository;
    private final com.heapdump.analyzer.service.UserSessionService userSessions;
    private final CurrentPasswordGuard passwordGuard;
    private final EndedSessionRegistry endedSessions;

    public AccountController(UserService userService,
                            MemoHistoryService memoHistoryService,
                            com.heapdump.analyzer.service.PasswordPolicyConfigService passwordPolicy,
                            LoginHistoryRepository loginHistoryRepository,
                            com.heapdump.analyzer.service.UserSessionService userSessions,
                            CurrentPasswordGuard passwordGuard,
                            EndedSessionRegistry endedSessions) {
        this.userService = userService;
        this.memoHistoryService = memoHistoryService;
        this.passwordPolicy = passwordPolicy;
        this.loginHistoryRepository = loginHistoryRepository;
        this.userSessions = userSessions;
        this.passwordGuard = passwordGuard;
        this.endedSessions = endedSessions;
    }

    /**
     * 현재 비밀번호를 확인하는 본인 변경을 실행한다 — 한 세션에서 {@link CurrentPasswordGuard#MAX_FAILURES}번 틀리면
     * 그 세션을 끊는다(보안 조치 S2-010). 실패는 감사 로그에 남긴다(비밀번호 값은 절대 넣지 않는다).
     *
     * @return 정상 처리면 {@code null}, 세션을 끊었으면 그대로 돌려줄 401 응답
     */
    private ResponseEntity<Map<String, Object>> withPasswordGuard(String action, Principal principal,
                                                                  HttpServletRequest request, Runnable change) {
        String sid = request.getSession().getId();
        if (!passwordGuard.begin(sid)) return endGuessingSession(action, principal, request);
        try {
            change.run();
            passwordGuard.clear(sid);
            return null;
        } catch (CurrentPasswordMismatchException e) {
            int left = passwordGuard.remaining(sid);
            logger.warn("[Account] action={} result=FAIL reason={} remaining={} by={}",
                    action, AuthUtil.logSafe(e.getMessage()), left, AuthUtil.who(principal));
            if (left == 0) return endGuessingSession(action, principal, request);
            throw new IllegalArgumentException(e.getMessage() + " (" + left + "번 더 틀리면 로그아웃됩니다)");
        } catch (IllegalArgumentException e) {
            passwordGuard.release(sid);
            logger.warn("[Account] action={} result=FAIL reason={} by={}",
                    action, AuthUtil.logSafe(e.getMessage()), AuthUtil.who(principal));
            throw e;
        } catch (RuntimeException e) {
            passwordGuard.release(sid);   // DB 장애 등 — 사용자가 틀린 것이 아니다
            throw e;
        }
    }

    /** 세션을 끊고, 미인증 응답(SecurityConfig.writeApiError)과 같은 모양의 401 로 이유를 알린다. */
    private ResponseEntity<Map<String, Object>> endGuessingSession(String action, Principal principal,
                                                                   HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            endedSessions.remember(session.getId(), EndedSessionRegistry.PASSWORD_CHECK);
            session.invalidate();
        }
        logger.warn("[Session] action=terminate-self reason=password-guessing source={} by={}",
                action, AuthUtil.who(principal));
        Map<String, Object> res = new HashMap<>();
        res.put("success", false);
        res.put("code", "SESSION_EXPIRED");
        res.put("error", EndedSessionRegistry.messageOf(EndedSessionRegistry.PASSWORD_CHECK));
        res.put("ended", EndedSessionRegistry.PASSWORD_CHECK);
        return ResponseEntity.status(401).body(res);
    }

    static final String OTHER_SESSIONS_LEFT =
            "변경은 저장됐지만 다른 곳에 열려 있는 내 접속을 끊지 못했습니다. 관리자에게 접속 종료를 요청하세요.";

    /**
     * 본인 비밀번호·OTP 를 바꾼 뒤 <b>지금 쓰는 세션은 남기고</b> 다른 곳의 세션을 모두 끊는다(보안 조치 S2-002) —
     * 탈취된 세션이나 다른 PC 에 열어 둔 세션이 옛 자격으로 남지 않게. 응답에 끊은 수를 싣는다(실패 시 -1 + {@code sessionWarning}, S6-004).
     */
    private void endOtherSessions(Principal principal, String reason, HttpServletRequest request, Map<String, Object> res) {
        String keep = request.getSession(false) != null ? request.getSession(false).getId() : null;
        int terminated = userSessions.terminateAllFor(principal.getName(), keep, reason, AuthUtil.who(principal));
        res.put("otherSessionsTerminated", terminated);
        if (terminated < 0) res.put("sessionWarning", OTHER_SESSIONS_LEFT);
    }

    // ── 페이지 ────────────────────────────────────────────────

    @GetMapping("/account")
    public String accountPage(Principal principal, Model model, HttpServletRequest request) {
        String username = principal.getName();
        User user = userService.findByUsername(username)
                .orElseThrow(() -> new IllegalArgumentException("사용자를 찾을 수 없습니다."));
        model.addAttribute("user", user);
        model.addAttribute("memoAutosave", UserService.isMemoAutosaveOn(user));
        // 메모장 폰트도 렌더 시점에 내려준다 — 스크립트로 나중에 바꾸면 다른 글꼴로 한 번 그려져 흔들린다 (함정 111)
        model.addAttribute("memoFont", UserService.memoFontOf(user));
        // 레이아웃은 서버가 렌더 시점에 <html> 클래스로 내려준다 — 클라이언트 스크립트로 적용하면 화면이 한 번 튄다
        model.addAttribute("accountLayout", UserService.accountLayoutOf(user));
        // 비밀번호 만료 정책 상태 (본인 계정 기준) — 표시 문자열은 컨트롤러에서 조립(Thymeleaf 단순화)
        boolean pwEnabled = passwordPolicy.isEnabled() && !passwordPolicy.isExempt(user);
        boolean pwExpired = passwordPolicy.isExpired(user);
        java.time.LocalDateTime expiresAt = passwordPolicy.expiresAt(user);
        Long daysLeft = passwordPolicy.daysUntilExpiry(user);
        String pwExpiryText = null;
        if (pwEnabled && expiresAt != null) {
            pwExpiryText = expiresAt.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd")) + " 만료"
                    + (daysLeft != null ? " (D-" + daysLeft + ")" : "");
        }
        // 만료 7일 이하(또는 이미 만료) + 정책 활성 시에만 상단 경고 뱃지 표기 (미설정 시 미표기)
        boolean pwWarnSoon = pwEnabled && daysLeft != null && daysLeft <= 7;
        model.addAttribute("pwExpiryEnabled", pwEnabled);
        model.addAttribute("pwExpired", pwExpired);
        model.addAttribute("pwExpiryText", pwExpiryText);
        model.addAttribute("pwWarnSoon", pwWarnSoon);
        model.addAttribute("pwDaysLeft", daysLeft);
        HttpSession session = request.getSession(false);
        model.addAllAttributes(recentLoginModel(loadRecentLogins(username), session != null ? session.getId() : null));
        return "account";
    }

    /** 최근 로그인 성공 2건. 조회 실패는 계정 화면을 막지 않는다 — 두 칸만 '—' 로 보인다. */
    private List<LoginHistory> loadRecentLogins(String username) {
        try {
            return loginHistoryRepository.findTop2ByUsernameAndStatusOrderByLoginAtDesc(
                    username, LoginHistory.Status.SUCCESS);
        } catch (Exception e) {
            logger.warn("[Account] 최근 접속 조회 실패 — 계정 정보는 최근 접속 없이 표시: user={} err={}", username, e.getMessage());
            return Collections.emptyList();
        }
    }

    /**
     * 계정 정보의 '최근 접속'·'이전 접속' 모델 (최신순 로그인 성공 행 → 표시 값).
     * <ul>
     *   <li>최근 접속 = 마지막 로그인 성공 — Accounts 사용자 목록의 '최근 접속' 과 같은 정의다.
     *       이 화면을 보는 사람은 로그인한 본인이라 대개 지금 이 접속이고, 그때는 {@code lastLoginCurrent}
     *       (login_history.session_id == 현재 세션 — 함정 1 의 이벤트 선택 덕에 일치한다)로 '현재 세션' 을 붙인다.
     *       다른 기기에서 그 뒤에 로그인했다면 표시가 빠진다.</li>
     *   <li>이전 접속 = 그 직전 로그인 성공. 기억에 없는 접속을 알아채는 데 쓰이는 건 이쪽이다.</li>
     * </ul>
     * 기록이 없으면 값이 null 이고 화면은 '—'.
     */
    static Map<String, Object> recentLoginModel(List<LoginHistory> rows, String currentSessionId) {
        Map<String, Object> m = new HashMap<>();
        LoginHistory last = rows != null && !rows.isEmpty() ? rows.get(0) : null;
        LoginHistory prev = rows != null && rows.size() > 1 ? rows.get(1) : null;
        m.put("lastLoginAt", formatLoginAt(last));
        m.put("lastLoginIp", last != null ? last.getIp() : null);
        m.put("lastLoginCurrent", last != null && currentSessionId != null
                && Objects.equals(currentSessionId, last.getSessionId()));
        m.put("prevLoginAt", formatLoginAt(prev));
        m.put("prevLoginIp", prev != null ? prev.getIp() : null);
        return m;
    }

    private static String formatLoginAt(LoginHistory h) {
        return h != null && h.getLoginAt() != null ? h.getLoginAt().format(LOGIN_AT_FMT) : null;
    }

    /**
     * /account/memo — 개인 메모장 새창(팝업) 전용 자립형 페이지.
     * 과거에는 about:blank 팝업에 document.write 로 마크업만 넣고 저장 로직은 부모(/account)
     * 문서의 함수를 호출했다. 부모가 다른 페이지로 이동하면 부모 Document 와 그 JS 컨텍스트가
     * 폐기돼 팝업의 저장이 조용히 실패했다. 이 라우트는 팝업이 자기 스크립트로
     * /api/account/memo 를 직접 호출하게 해 opener 생존 여부와 무관하게 만든다.
     */
    @GetMapping("/account/memo")
    public String accountMemoPage(Principal principal, Model model) {
        User user = userService.findByUsername(principal.getName())
                .orElseThrow(() -> new IllegalArgumentException("사용자를 찾을 수 없습니다."));
        model.addAttribute("user", user);
        model.addAttribute("memoAutosave", UserService.isMemoAutosaveOn(user));
        model.addAttribute("memoFont", UserService.memoFontOf(user));   // 함정 111
        return "account-memo";
    }

    // ── 비밀번호 변경 ─────────────────────────────────────────

    @PostMapping("/api/account/password")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> changePassword(@RequestBody Map<String, String> body,
                                                              Principal principal, HttpServletRequest request) {
        String current = body.get("currentPassword");
        String next    = body.get("newPassword");
        String confirm = body.get("confirmPassword");
        ResponseEntity<Map<String, Object>> ended = withPasswordGuard("password-change", principal, request, () -> {
            if (next == null || confirm == null || !next.equals(confirm)) {
                throw new IllegalArgumentException("새 비밀번호와 확인 입력이 일치하지 않습니다.");
            }
            userService.changeOwnPassword(principal.getName(), current, next);
        });
        if (ended != null) return ended;
        logger.info("[Account] action=password-change result=OK by={}", AuthUtil.who(principal));
        Map<String, Object> res = new HashMap<>();
        endOtherSessions(principal, "own-password-change", request, res);
        res.put("success", true);
        return ResponseEntity.ok(res);
    }

    // ── OTP 초기화 (자기서비스) ────────────────────────────────

    @PostMapping("/api/account/otp-reset")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> resetOwnOtp(@RequestBody Map<String, String> body,
                                                           Principal principal, HttpServletRequest request) {
        ResponseEntity<Map<String, Object>> ended = withPasswordGuard("otp-reset", principal, request,
                () -> userService.resetOwnOtp(principal.getName(), body.get("currentPassword")));
        if (ended != null) return ended;
        logger.info("[Account] action=otp-reset result=OK by={}", AuthUtil.who(principal));
        Map<String, Object> res = new HashMap<>();
        endOtherSessions(principal, "own-otp-reset", request, res);
        res.put("success", true);
        return ResponseEntity.ok(res);
    }

    // ── 메모장 ──────────────────────────────────────────────

    @GetMapping("/api/account/memo")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> getMemo(Principal principal) {
        User user = userService.getOwnMemo(principal.getName())
                .orElseThrow(() -> new IllegalArgumentException("사용자를 찾을 수 없습니다."));
        Map<String, Object> res = new HashMap<>();
        res.put("memo", user.getMemo() == null ? "" : user.getMemo());
        res.put("memoUpdatedAt", user.getMemoUpdatedAt());
        res.put("memoFont", user.getMemoFont() == null ? "d2coding" : user.getMemoFont());
        res.put("memoAutosave", UserService.isMemoAutosaveOn(user));
        return ResponseEntity.ok(res);
    }

    @PostMapping("/api/account/memo-autosave")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> saveMemoAutosave(@RequestBody Map<String, Object> body,
                                                                Principal principal) {
        boolean on = Boolean.TRUE.equals(body.get("autosave")) || "true".equals(String.valueOf(body.get("autosave")));
        userService.saveMemoAutosave(principal.getName(), on);
        // 켜고 끄는 토글이라 드물다 — 입력을 멈출 때마다 오는 것은 아래 saveMemo(자동 저장 본체)다
        logger.info("[Account] action=memo-autosave value={} by={}", on, AuthUtil.who(principal));
        Map<String, Object> res = new HashMap<>();
        res.put("success", true);
        res.put("autosave", on);
        return ResponseEntity.ok(res);
    }

    /**
     * 화면 소개 모달 '더 이상 보지 않기' 저장·해제 (본인 계정). page = core | gclog | threaddump | sosreport, 그 밖은 400.
     * 화면: /js/page-intro.js
     */
    @PostMapping("/api/account/intro")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> saveIntroHidden(@RequestBody Map<String, Object> body,
                                                               Principal principal) {
        Object rawPage = body.get("page");
        UserService.IntroPage page = UserService.IntroPage.ofKey(rawPage instanceof String ? (String) rawPage : null).orElse(null);
        Map<String, Object> res = new HashMap<>();
        if (page == null) {
            res.put("success", false);
            res.put("error", "알 수 없는 화면입니다.");
            return ResponseEntity.badRequest().body(res);
        }
        boolean hidden = Boolean.TRUE.equals(body.get("hidden")) || "true".equals(String.valueOf(body.get("hidden")));
        userService.saveIntroHidden(principal.getName(), page, hidden);
        logger.info("[Account] action=intro page={} hidden={} by={}", page.key(), hidden, AuthUtil.who(principal));
        res.put("success", true);
        res.put("page", page.key());
        res.put("hidden", hidden);
        return ResponseEntity.ok(res);
    }

    /** My Account 레이아웃 저장 (본인 계정). stack | split 외의 값은 400. */
    @PostMapping("/api/account/layout")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> saveAccountLayout(@RequestBody Map<String, String> body,
                                                                 Principal principal) {
        userService.saveAccountLayout(principal.getName(), body.get("layout"));
        logger.info("[Account] action=layout value={} by={}", AuthUtil.logSafe(body.get("layout")), AuthUtil.who(principal));
        Map<String, Object> res = new HashMap<>();
        res.put("success", true);
        res.put("layout", body.get("layout"));
        return ResponseEntity.ok(res);
    }

    @PostMapping("/api/account/memo-font")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> saveMemoFont(@RequestBody Map<String, String> body,
                                                            Principal principal) {
        userService.saveMemoFont(principal.getName(), body.get("font"));
        logger.info("[Account] action=memo-font value={} by={}", AuthUtil.logSafe(body.get("font")), AuthUtil.who(principal));
        Map<String, Object> res = new HashMap<>();
        res.put("success", true);
        return ResponseEntity.ok(res);
    }

    @PostMapping("/api/account/memo")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> saveMemo(@RequestBody Map<String, String> body,
                                                        Principal principal) {
        LocalDateTime updatedAt = userService.saveMemo(principal.getName(), body.get("memo"));
        // 자동 저장이 입력을 멈출 때마다 부르므로 DEBUG. 메모 본문은 남기지 않는다(길이만)
        String memo = body.get("memo");
        logger.debug("[Account] action=memo-save length={} by={}", memo == null ? 0 : memo.length(), AuthUtil.who(principal));
        Map<String, Object> res = new HashMap<>();
        res.put("success", true);
        res.put("memoUpdatedAt", updatedAt);
        return ResponseEntity.ok(res);
    }

    @DeleteMapping("/api/account/memo")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> clearMemo(Principal principal) {
        userService.clearMemo(principal.getName());
        logger.info("[Account] action=memo-clear by={}", AuthUtil.who(principal));
        Map<String, Object> res = new HashMap<>();
        res.put("success", true);
        return ResponseEntity.ok(res);
    }

    // ── 메모 변경 이력 ───────────────────────────────────────
    // 모든 엔드포인트가 principal 기준 본인 것만 다룬다. 소유권 검증은
    // MemoHistoryService.require() 가 쿼리(findByIdAndUsername)로 수행하므로
    // id 를 바꿔 넣어도 남의 스냅샷에 접근할 수 없다.

    @GetMapping("/api/account/memo/history")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> memoHistoryList(Principal principal) {
        Map<String, Object> res = new HashMap<>();
        res.put("success", true);
        res.put("enabled", memoHistoryService.isEnabled());
        res.put("retentionDays", memoHistoryService.getRetentionDays());
        res.put("maxPerUser", memoHistoryService.getMaxPerUser());
        res.put("items", memoHistoryService.list(principal.getName()));
        return ResponseEntity.ok(res);
    }

    @GetMapping("/api/account/memo/history/{id}")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> memoHistoryDetail(@PathVariable Long id, Principal principal) {
        MemoHistory h = memoHistoryService.require(principal.getName(), id);
        Map<String, Object> res = new HashMap<>();
        res.put("success", true);
        res.put("id", h.getId());
        res.put("memo", h.getMemo() == null ? "" : h.getMemo());
        res.put("createdAt", h.getCreatedAt());
        res.put("byteSize", h.getByteSize());
        res.put("reason", h.getReason());
        return ResponseEntity.ok(res);
    }

    /** 해당 시점으로 복원. 복원 직전 내용도 이력에 남아 다시 되돌릴 수 있다. */
    @PostMapping("/api/account/memo/history/{id}/restore")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> memoHistoryRestore(@PathVariable Long id, Principal principal) {
        UserService.RestoredMemo restored = userService.restoreMemo(principal.getName(), id);
        logger.info("[Account] action=memo-restore historyId={} by={}", id, AuthUtil.who(principal));
        Map<String, Object> res = new HashMap<>();
        res.put("success", true);
        res.put("memo", restored.memo());
        res.put("memoUpdatedAt", restored.memoUpdatedAt());
        return ResponseEntity.ok(res);
    }

    /** 저장 시점 개별 삭제. 현재 메모(users.memo)에는 영향이 없다. */
    @DeleteMapping("/api/account/memo/history/{id}")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> memoHistoryDelete(@PathVariable Long id, Principal principal) {
        long remaining = memoHistoryService.delete(principal.getName(), id);
        Map<String, Object> res = new HashMap<>();
        res.put("success", true);
        res.put("deleted", 1);
        res.put("remaining", remaining);
        return ResponseEntity.ok(res);
    }

    @DeleteMapping("/api/account/memo/history")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> memoHistoryClear(Principal principal) {
        int deleted = memoHistoryService.deleteAll(principal.getName());
        Map<String, Object> res = new HashMap<>();
        res.put("success", true);
        res.put("deleted", deleted);
        res.put("remaining", 0);
        return ResponseEntity.ok(res);
    }
}
