package com.heapdump.analyzer.controller;

import com.heapdump.analyzer.model.entity.AccountRequest;
import com.heapdump.analyzer.model.entity.User;
import com.heapdump.analyzer.service.AccountRequestService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import com.heapdump.analyzer.util.AuthUtil;
import com.heapdump.analyzer.util.RateLimiter;

import jakarta.servlet.http.HttpServletRequest;
import java.security.Principal;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@RestController
public class AccountRequestController {

    private static final Logger logger = LoggerFactory.getLogger(AccountRequestController.class);

    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final AccountRequestService service;
    private final RateLimiter signupLimiter = new RateLimiter(5, 60_000);

    public AccountRequestController(AccountRequestService service) {
        this.service = service;
    }

    @PostMapping("/api/account-requests")
    public ResponseEntity<Map<String, Object>> submit(@RequestBody Map<String, String> body,
                                                      HttpServletRequest request) {
        Map<String, Object> result = new HashMap<>();
        String ip = clientIp(request);
        if (!signupLimiter.isAllowed(ip)) {
            result.put("success", false);
            result.put("message", "요청이 너무 많습니다. 잠시 후 다시 시도하세요.");
            return ResponseEntity.status(429).body(result);
        }
        // 비인증 경로라 수행자는 anonymous — 신청한 사용자명은 검증 전 값일 수 있어 logSafe 로 한 줄을 지킨다
        String username = nz(body.get("username"));
        try {
            String password = body.get("password");
            String displayName = nz(body.get("displayName"));
            String reason = nz(body.get("reason"));
            AccountRequest saved = service.submit(username, password, displayName, reason, ip);
            // IGNORED = 기존 사용자·대기 신청과 겹쳐 저장하지 않음(응답은 같은 성공 — 사용자명 존재 여부를 알리지 않는다)
            logger.info("[AccountRequest] action=submit username={} result={} ip={} by=anonymous",
                    AuthUtil.logSafe(username), saved != null ? "OK" : "IGNORED", AuthUtil.logSafe(ip));
            result.put("success", true);
            return ResponseEntity.ok(result);
        } catch (AccountRequestService.PendingLimitException e) {
            logger.warn("[AccountRequest] action=submit username={} result=FULL pendingLimit={} ip={} by=anonymous",
                    AuthUtil.logSafe(username), AccountRequestService.MAX_PENDING, AuthUtil.logSafe(ip));
            result.put("success", false);
            result.put("message", "지금은 처리를 기다리는 신청이 많아 새 신청을 받을 수 없습니다. 관리자에게 문의하세요.");
            return ResponseEntity.status(429).body(result);
        } catch (IllegalArgumentException e) {
            logger.info("[AccountRequest] action=submit username={} result=REJECTED reason={} ip={} by=anonymous",
                    AuthUtil.logSafe(username), AuthUtil.logSafe(e.getMessage()), AuthUtil.logSafe(ip));
            result.put("success", false);
            result.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(result);
        } catch (Exception e) {
            logger.warn("[AccountRequest] action=submit username={} result=ERROR ip={} by=anonymous — {}",
                    AuthUtil.logSafe(username), AuthUtil.logSafe(ip), AuthUtil.logSafe(e.toString()));
            result.put("success", false);
            result.put("message", "신청 처리 중 오류가 발생했습니다.");
            return ResponseEntity.badRequest().body(result);
        }
    }

    @GetMapping("/api/admin/account-requests")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Map<String, Object>> list(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String q) {

        int safeSize = Math.min(Math.max(size, 1), 200);
        Pageable pageable = PageRequest.of(Math.max(page, 0), safeSize,
                Sort.by(Sort.Direction.DESC, "requestedAt"));
        Page<AccountRequest> result = service.list(status, q, pageable);

        List<Map<String, Object>> items = new ArrayList<>();
        for (AccountRequest r : result.getContent()) {
            Map<String, Object> m = new HashMap<>();
            m.put("id", r.getId());
            m.put("username", r.getUsername());
            m.put("displayName", r.getDisplayName());
            m.put("reason", r.getReason());
            m.put("status", r.getStatus().name());
            m.put("requestedAt", r.getRequestedAt() != null ? r.getRequestedAt().format(DT_FMT) : null);
            m.put("processedAt", r.getProcessedAt() != null ? r.getProcessedAt().format(DT_FMT) : null);
            m.put("processedBy", r.getProcessedBy());
            m.put("rejectReason", r.getRejectReason());
            m.put("requestIp", r.getRequestIp());
            items.add(m);
        }

        Map<String, Object> body = new HashMap<>();
        body.put("items", items);
        body.put("page", result.getNumber());
        body.put("size", result.getSize());
        body.put("totalElements", result.getTotalElements());
        body.put("totalPages", result.getTotalPages());
        body.put("pendingCount", service.pendingCount());
        return ResponseEntity.ok(body);
    }

    @GetMapping("/api/admin/account-requests/pending-count")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Map<String, Object>> pendingCount() {
        Map<String, Object> body = new HashMap<>();
        body.put("count", service.pendingCount());
        return ResponseEntity.ok(body);
    }

    @PostMapping("/api/admin/account-requests/{id}/approve")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Map<String, Object>> approve(@PathVariable Long id,
                                                       @RequestBody(required = false) Map<String, String> body,
                                                       Principal principal) {
        Map<String, Object> result = new HashMap<>();
        try {
            User.Role role = User.Role.USER;
            if (body != null && body.get("role") != null) {
                try { role = User.Role.valueOf(body.get("role")); }
                catch (IllegalArgumentException e) {
                    // 종전 동작(USER 로 승인) 유지 — 다만 요청한 권한과 다르게 승인됐다는 사실은 남긴다
                    logger.warn("[AccountRequest] 알 수 없는 권한 값 {} — USER 로 승인 (id={})", body.get("role"), id);
                }
            }
            String approver = principal != null ? principal.getName() : "unknown";
            service.approve(id, role, approver);
            result.put("success", true);
            return ResponseEntity.ok(result);
        } catch (IllegalArgumentException e) {
            result.put("success", false);
            result.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(result);
        }
    }

    @PostMapping("/api/admin/account-requests/{id}/reject")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Map<String, Object>> reject(@PathVariable Long id,
                                                      @RequestBody(required = false) Map<String, String> body,
                                                      Principal principal) {
        Map<String, Object> result = new HashMap<>();
        try {
            String reason = body != null ? body.get("reason") : null;
            String approver = principal != null ? principal.getName() : "unknown";
            service.reject(id, reason, approver);
            result.put("success", true);
            return ResponseEntity.ok(result);
        } catch (IllegalArgumentException e) {
            result.put("success", false);
            result.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(result);
        }
    }

    @DeleteMapping("/api/admin/account-requests/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable Long id, Principal principal) {
        Map<String, Object> result = new HashMap<>();
        try {
            service.deleteRequest(id);
            logger.info("[AccountRequest] action=delete id={} by={}", id, AuthUtil.who(principal));
            result.put("success", true);
            return ResponseEntity.ok(result);
        } catch (IllegalArgumentException e) {
            logger.warn("[AccountRequest] action=delete FAILED id={} by={} — {}",
                    id, AuthUtil.who(principal), AuthUtil.logSafe(e.getMessage()));
            result.put("success", false);
            result.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(result);
        }
    }

    @Scheduled(fixedDelay = 300_000)
    public void cleanupRateLimiter() {
        signupLimiter.evictExpired();
    }

    private static String nz(String s) {
        if (s == null) return null;
        s = s.trim();
        return s.isEmpty() ? null : s;
    }

    /**
     * 요청 제한의 키 — 신뢰 프록시가 보낸 헤더만 믿는다(보안 조치 S1-011). 종전엔 X-Forwarded-For 를 무조건 믿어
     * 헤더만 바꾸면 IP 기준 제한이 사라졌다(H15).
     */
    private static String clientIp(HttpServletRequest req) {
        return com.heapdump.analyzer.util.ClientIp.resolve(req);
    }
}
