package com.heapdump.analyzer.service;

import com.heapdump.analyzer.model.entity.AccountRequest;
import com.heapdump.analyzer.model.entity.User;
import com.heapdump.analyzer.repository.AccountRequestRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import jakarta.persistence.criteria.Predicate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

@Service
public class AccountRequestService {

    private static final Logger logger = LoggerFactory.getLogger(AccountRequestService.class);

    private final AccountRequestRepository repository;
    private final UserService userService;
    private final PasswordEncoder passwordEncoder;

    public AccountRequestService(AccountRequestRepository repository,
                                 UserService userService,
                                 PasswordEncoder passwordEncoder) {
        this.repository = repository;
        this.userService = userService;
        this.passwordEncoder = passwordEncoder;
    }

    /** 처리 대기 신청 총량 상한 — 넘으면 새 신청을 받지 않는다(보안 조치 S2-009). IP 당 분당 5건 제한만으로는 여러 주소·긴 시간에 걸친 누적을 못 막는다. */
    public static final int MAX_PENDING = 50;
    /** 열 길이(display_name 100 · reason 500)와 같다. 넘으면 저장 예외가 '처리 중 오류' 로 바뀌던 것을 먼저 막는다. */
    public static final int MAX_DISPLAY_NAME = 100;
    public static final int MAX_REASON = 500;

    /** 대기 신청이 상한에 닿아 받지 않음 — 컨트롤러가 429 로 바꾼다. 사용자명과 무관한 응답이라 계정 존재를 드러내지 않는다. */
    public static class PendingLimitException extends RuntimeException implements com.heapdump.analyzer.util.UserFacing {
        public PendingLimitException() { super("pending-limit"); }
    }

    /** 표시 이름·신청 사유 검사(S2-009). 사유는 줄바꿈·탭만 허용하고, 표시 이름은 제어 문자를 받지 않는다. */
    static void validateDetails(String displayName, String reason) {
        if (displayName != null) {
            if (displayName.length() > MAX_DISPLAY_NAME) {
                throw new IllegalArgumentException("표시 이름은 " + MAX_DISPLAY_NAME + "자까지 입력할 수 있습니다.");
            }
            if (displayName.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("표시 이름에 쓸 수 없는 문자가 들어 있습니다.");
            }
        }
        if (reason != null) {
            if (reason.length() > MAX_REASON) {
                throw new IllegalArgumentException("신청 사유는 " + MAX_REASON + "자까지 입력할 수 있습니다.");
            }
            if (reason.chars().anyMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t')) {
                throw new IllegalArgumentException("신청 사유에 쓸 수 없는 문자가 들어 있습니다.");
            }
        }
    }

    @Transactional
    public AccountRequest submit(String username, String password, String displayName,
                                 String reason, String requestIp) {
        UserService.validateUsername(username);
        UserService.validatePassword(password, username);
        validateDetails(displayName, reason);
        // 상한 판정은 사용자명 존재 확인보다 앞이다 — 꽉 찼을 때는 누구에게나 같은 응답이라 존재 여부가 드러나지 않는다
        long pending = repository.countByStatus(AccountRequest.Status.PENDING);
        if (pending >= MAX_PENDING) {
            logger.warn("[AccountRequest] 대기 신청 상한({}) 도달 — 새 신청을 받지 않음. 관리자가 신청 탭에서 처리해야 합니다.", MAX_PENDING);
            throw new PendingLimitException();
        }

        String encoded = passwordEncoder.encode(password);

        if (userService.existsByUsername(username)) {
            logger.warn("[AccountRequest] 기존 사용자명과 충돌 — 무시: username={}", username);
            return null;
        }
        if (repository.existsByUsernameAndStatus(username, AccountRequest.Status.PENDING)) {
            logger.warn("[AccountRequest] 대기 중 신청과 충돌 — 무시: username={}", username);
            return null;
        }

        AccountRequest req = new AccountRequest();
        req.setUsername(username);
        req.setPassword(encoded);
        req.setDisplayName(displayName);
        req.setReason(reason);
        req.setStatus(AccountRequest.Status.PENDING);
        req.setRequestIp(requestIp);
        AccountRequest saved = repository.save(req);
        logger.info("[AccountRequest] submitted username={} ip={}", username, requestIp);
        return saved;
    }

    public Page<AccountRequest> list(String status, String q, Pageable pageable) {
        Specification<AccountRequest> spec = (root, cq, cb) -> {
            List<Predicate> ps = new ArrayList<>();
            if (status != null && !status.isEmpty()) {
                try {
                    ps.add(cb.equal(root.get("status"), AccountRequest.Status.valueOf(status)));
                } catch (IllegalArgumentException e) {
                    logger.debug("[AccountRequest] 알 수 없는 상태 필터 무시: {}", status);
                }
            }
            if (q != null && !q.trim().isEmpty()) {
                String like = "%" + q.trim().toLowerCase() + "%";
                ps.add(cb.or(
                        cb.like(cb.lower(root.get("username")), like),
                        cb.like(cb.lower(cb.coalesce(root.get("displayName"), "")), like)
                ));
            }
            return ps.isEmpty() ? null : cb.and(ps.toArray(new Predicate[0]));
        };
        return repository.findAll(spec, pageable);
    }

    public long pendingCount() {
        return repository.countByStatus(AccountRequest.Status.PENDING);
    }

    @Transactional
    public AccountRequest approve(Long id, User.Role role, String approverUsername) {
        AccountRequest req = repository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("신청을 찾을 수 없습니다: " + id));
        if (req.getStatus() != AccountRequest.Status.PENDING) {
            throw new IllegalArgumentException("이미 처리된 신청입니다.");
        }
        if (userService.existsByUsername(req.getUsername())) {
            throw new IllegalArgumentException("이미 동일 사용자명이 존재합니다. 신청을 거부하세요.");
        }
        User.Role effectiveRole = (role != null) ? role : User.Role.USER;
        userService.createUserWithEncodedPassword(
                req.getUsername(), req.getPassword(), req.getDisplayName(), effectiveRole);

        req.setStatus(AccountRequest.Status.APPROVED);
        req.setProcessedAt(LocalDateTime.now());
        req.setProcessedBy(approverUsername);
        AccountRequest saved = repository.save(req);
        logger.info("[AccountRequest] approved id={} username={} by={}", id, req.getUsername(), approverUsername);
        return saved;
    }

    @Transactional
    public AccountRequest reject(Long id, String rejectReason, String approverUsername) {
        AccountRequest req = repository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("신청을 찾을 수 없습니다: " + id));
        if (req.getStatus() != AccountRequest.Status.PENDING) {
            throw new IllegalArgumentException("이미 처리된 신청입니다.");
        }
        req.setStatus(AccountRequest.Status.REJECTED);
        req.setProcessedAt(LocalDateTime.now());
        req.setProcessedBy(approverUsername);
        req.setRejectReason(rejectReason);
        AccountRequest saved = repository.save(req);
        logger.info("[AccountRequest] rejected id={} username={} by={}", id, req.getUsername(), approverUsername);
        return saved;
    }

    @Transactional
    public void deleteRequest(Long id) {
        AccountRequest req = repository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("신청을 찾을 수 없습니다: " + id));
        if (req.getStatus() == AccountRequest.Status.PENDING) {
            throw new IllegalArgumentException("대기 중인 신청은 삭제할 수 없습니다. 거부 처리하세요.");
        }
        repository.deleteById(id);
    }
}
