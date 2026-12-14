package com.heapdump.analyzer.service;

import com.heapdump.analyzer.config.HeapDumpConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import java.util.Map;

/**
 * 동시 로그인 제한 ON/OFF 설정 (2026-12-14, 보안 조치 S2-006 후속).
 *
 * <p>켜면 한 계정은 한 곳에서만 로그인한 상태로 남는다 — 새로 로그인을 끝내면 그 계정의 다른 세션을 끊는다.
 * 실행은 {@link ConcurrentLoginGuard} 가 맡고, 여기는 값 보관과 영속화만 한다
 * ({@link AccountLockPolicyConfigService} 와 같은 3-hook 패턴, LLM_RAG.md 함정 40 의 5곳 —
 * {@code HeapDumpConfig} {@code @Value}·{@link #init()}·{@link #applyFromSettings}·{@link #collectSettings}·
 * {@link #collectApplicationProperties}). 영속화 트리거는 {@code HeapDumpAnalyzerService} facade setter 가 한다.
 */
@Component
public class ConcurrentLoginConfigService {

    private static final Logger logger = LoggerFactory.getLogger(ConcurrentLoginConfigService.class);

    static final String SETTINGS_KEY = "concurrentLoginLimit";
    static final String PROPERTY_KEY = "security.session.concurrent-login-limit";

    private final HeapDumpConfig config;

    /** true = 계정당 세션 1개(새 로그인이 옛 세션을 끊음). false(기본) = 종전처럼 제한 없음 */
    private volatile boolean limitEnabled = false;

    public ConcurrentLoginConfigService(HeapDumpConfig config) {
        this.config = config;
    }

    @PostConstruct
    public void init() {
        this.limitEnabled = config.isConcurrentLoginLimit();
    }

    public boolean isEnabled() {
        return limitEnabled;
    }

    public void setEnabled(boolean enabled) {
        this.limitEnabled = enabled;
        logger.info("[Session] concurrent-login-limit={}", enabled);
    }

    // ── Settings 영속화 hook ─────────────────────────────────────

    public void applyFromSettings(Map<String, Object> saved) {
        if (saved.containsKey(SETTINGS_KEY)) {
            this.limitEnabled = Boolean.parseBoolean(String.valueOf(saved.get(SETTINGS_KEY)));
        }
    }

    public void collectSettings(Map<String, Object> settings) {
        settings.put(SETTINGS_KEY, limitEnabled);
    }

    public void collectApplicationProperties(Map<String, String> updates) {
        updates.put(PROPERTY_KEY, String.valueOf(limitEnabled));
    }
}
