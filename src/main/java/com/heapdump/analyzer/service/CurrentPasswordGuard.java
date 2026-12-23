package com.heapdump.analyzer.service;

import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 로그인한 세션에서 현재 비밀번호를 계속 대입하는 것을 막는다 (보안 조치 S2-010, AUTH_SECURITY.md 함정 130).
 *
 * <p>비밀번호 변경과 OTP 초기화가 한 횟수를 함께 쓴다. {@value #MAX_FAILURES}번 틀린 세션은 호출자가 끊는다.
 * 계정이 아니라 <b>세션</b> 단위로 센다 — 끊긴 세션은 다시 쓸 수 없고 새 세션은 비밀번호를 알아야 생기므로
 * 대입은 여기서 끝나고, 정상 사용자는 다시 로그인해 바로 이어 쓸 수 있다.
 *
 * <p>횟수는 비교 <b>앞</b>에서 올린다. 뒤에서 올리면 동시에 보낸 요청이 모두 검사를 통과한다.
 * 메모리에만 두며(재기동하면 0부터), 세션 ID 는 로그에 남기지 않는다.
 */
@Component
public class CurrentPasswordGuard {

    public static final int MAX_FAILURES = 5;
    static final int MAX_ENTRIES = 10_000;

    /** 세션 ID → 틀린 횟수(진행 중인 시도 포함). 가장 오래 쓰지 않은 것부터 버린다. */
    private final Map<String, Integer> attempts = new LinkedHashMap<>(16, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
            return size() > MAX_ENTRIES;
        }
    };

    /** 비교하기 전에 부른다. {@code false} 면 이미 한도에 닿은 세션이라 비교하지 말고 끊는다. */
    public synchronized boolean begin(String sessionId) {
        int n = attempts.getOrDefault(sessionId, 0);
        if (n >= MAX_FAILURES) return false;
        attempts.put(sessionId, n + 1);
        return true;
    }

    /** 현재 비밀번호가 틀렸을 때 남은 횟수. 0 이면 끊는다. */
    public synchronized int remaining(String sessionId) {
        return Math.max(0, MAX_FAILURES - attempts.getOrDefault(sessionId, 0));
    }

    /** 비밀번호 불일치가 아닌 이유(빈 값·새 비밀번호 정책 등)로 끝난 시도는 세지 않는다. 앞선 실패는 남긴다. */
    public synchronized void release(String sessionId) {
        attempts.computeIfPresent(sessionId, (k, n) -> n <= 1 ? null : n - 1);
    }

    /** 성공 — 처음부터 다시 센다. */
    public synchronized void clear(String sessionId) {
        attempts.remove(sessionId);
    }
}
