package com.heapdump.analyzer.repository;

import com.heapdump.analyzer.model.entity.User;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

public interface UserRepository extends JpaRepository<User, Long> {
    Optional<User> findByUsername(String username);
    boolean existsByUsername(String username);

    /**
     * OTP 실패 카운트 원자 증가 (동시 다중 브라우저 실패 시 카운트 유실 방지).
     * clearAutomatically — 증가 직후 재조회가 영속성 컨텍스트의 stale 엔티티를 반환하지 않도록.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update User u set u.otpFailCount = u.otpFailCount + 1 where u.id = :id")
    int incrementOtpFailCount(@Param("id") Long id);

    /**
     * 비밀번호 실패 카운트 원자 증가 (여러 브라우저/스크립트 동시 시도 시 카운트 유실 방지).
     * OTP 쪽과 동일 패턴 — 증가 직후 재조회가 stale 엔티티를 반환하지 않도록 clearAutomatically.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update User u set u.passwordFailCount = u.passwordFailCount + 1 where u.id = :id")
    int incrementPasswordFailCount(@Param("id") Long id);

    /** 비밀번호 실패 카운트 리셋 (로그인 성공 경로 — 엔티티 전체 save 없이 한 컬럼만 건드린다) */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update User u set u.passwordFailCount = 0 where u.id = :id")
    int resetPasswordFailCount(@Param("id") Long id);

    /**
     * OTP seed 재봉인 — 읽은 값이 그대로일 때만 바꾼다(compare-and-set). 기동 직후 그 사용자가 OTP 를 다시 등록해도
     * 새 값을 옛 값의 재봉인으로 덮지 않는다(보안 조치 H6, SecretRekeyService).
     */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update User u set u.otpSecret = :next where u.id = :id and u.otpSecret = :prev")
    int replaceOtpSecret(@Param("id") Long id, @Param("prev") String prev, @Param("next") String next);
}
