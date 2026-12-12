package com.heapdump.analyzer.service;

import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.util.ClientIp;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 클라이언트 IP — 프록시 IP 사용 ON/OFF 와 프록시 목록 (2026-12-12 v2.7.13, 보안 조치 S1-011 후속).
 *
 * <p>책임: 런타임 값 보관 + {@link ClientIp} 에 적용 + settings.json / application.properties 영속화 hook
 * ({@link AccountLockPolicyConfigService} 와 같은 3-hook 패턴, LLM_RAG.md 함정 40 의 5곳 — {@code HeapDumpConfig} {@code @Value}·
 * {@link #init()}·{@link #applyFromSettings}·{@link #collectSettings}·{@link #collectApplicationProperties}).
 * 영속화 트리거(persistSettings)는 호출자(HeapDumpAnalyzerService facade setter)가 담당한다.
 *
 * <p>기본은 <b>꺼짐</b> — X-Forwarded-For 등을 보지 않고 직접 연결한 주소를 기록한다. 앞단 프록시 뒤에서 운영하면 켜고 그 프록시 IP 를
 * 넣는다. 켜져 있어도 목록의 주소에서 온 요청의 헤더만 믿는다.
 */
@Component
public class ClientIpConfigService {

    private static final Logger logger = LoggerFactory.getLogger(ClientIpConfigService.class);

    /** 등록 가능한 프록시 항목 수 상한 — 설정 파일 비대화·실수 방어 */
    public static final int MAX_ENTRIES = 32;
    /** 입력 길이 상한 */
    public static final int MAX_INPUT_LENGTH = 1000;

    private final HeapDumpConfig config;

    private volatile boolean proxyEnabled = false;
    /** 정규화한 목록(유효한 IP·CIDR 만, 쉼표+공백) */
    private volatile String proxyAddresses = "";

    public ClientIpConfigService(HeapDumpConfig config) {
        this.config = config;
    }

    @PostConstruct
    public void init() {
        String raw = config.getProxyIpAddresses();
        List<String> invalid = ClientIp.invalidEntries(raw);
        if (!invalid.isEmpty()) {
            logger.warn("[ClientIp] security.proxy-ip.addresses 의 잘못된 항목을 건너뜀: {}", invalid);
        }
        this.proxyEnabled = config.isProxyIpEnabled();
        this.proxyAddresses = ClientIp.normalize(raw);
        apply("init");
    }

    // ── Getter ────────────────────────────────────────────────────

    public boolean isProxyEnabled()     { return proxyEnabled; }
    public String  getProxyAddresses()  { return proxyAddresses; }

    // ── 검증 ──────────────────────────────────────────────────────

    /**
     * 저장 전 검사. 문제가 없으면 {@code null}, 있으면 화면에 보여 줄 사유.
     * 끌 때도 목록을 검사한다 — 잘못된 값이 저장돼 있다가 켜는 순간 조용히 빠지지 않게.
     */
    public static String validate(boolean enabled, String addresses) {
        String a = addresses == null ? "" : addresses;
        if (a.length() > MAX_INPUT_LENGTH) {
            return "프록시 IP 입력이 너무 깁니다(" + MAX_INPUT_LENGTH + "자 이하).";
        }
        List<String> invalid = ClientIp.invalidEntries(a);
        if (!invalid.isEmpty()) {
            return "IP 또는 CIDR 형식이 아닌 항목이 있습니다: " + String.join(", ", shorten(invalid))
                    + " (모든 주소를 뜻하는 /0 은 쓸 수 없습니다)";
        }
        int n = ClientIp.countEntries(a);
        if (n > MAX_ENTRIES) {
            return "프록시 IP 는 최대 " + MAX_ENTRIES + "개까지 등록할 수 있습니다(입력 " + n + "개).";
        }
        if (enabled && n == 0) {
            return "프록시 IP 를 쓰려면 프록시 주소를 하나 이상 입력하세요.";
        }
        return null;
    }

    /** 사유 문구에 넣는 잘못된 항목 — 줄바꿈 등 제어문자는 지우고 길이를 자른다(응답·로그 위조 방지). */
    private static List<String> shorten(List<String> items) {
        return items.stream().limit(5)
                .map(s -> {
                    String t = s.replaceAll("\\p{Cntrl}", "");
                    return t.length() > 40 ? t.substring(0, 40) + "…" : t;
                })
                .toList();
    }

    // ── Setter ────────────────────────────────────────────────────

    /** 호출 전에 {@link #validate} 를 통과해야 한다. 목록은 유효한 항목만 남긴다. */
    public void setPolicy(boolean enabled, String addresses) {
        this.proxyEnabled = enabled;
        this.proxyAddresses = ClientIp.normalize(addresses);
        apply("update");
    }

    private void apply(String when) {
        ClientIp.configure(proxyEnabled, proxyAddresses);
        logger.info("[ClientIp] ({}) 프록시 IP 사용={} — {}", when, proxyEnabled ? "ON" : "OFF",
                proxyEnabled
                        ? "이 주소에서 온 요청은 X-Forwarded-For 등으로 실제 IP 를 기록: " + ClientIp.trustedProxies()
                        : "헤더를 무시하고 직접 연결한 주소를 기록");
    }

    // ── Settings 영속화 hook ─────────────────────────────────────

    public void applyFromSettings(Map<String, Object> saved) {
        boolean touched = false;
        if (saved.containsKey("proxyIpEnabled")) {
            this.proxyEnabled = Boolean.parseBoolean(String.valueOf(saved.get("proxyIpEnabled")));
            touched = true;
        }
        if (saved.containsKey("proxyIpAddresses")) {
            Object v = saved.get("proxyIpAddresses");
            String raw = v == null ? "" : String.valueOf(v);
            List<String> invalid = ClientIp.invalidEntries(raw);
            if (!invalid.isEmpty()) {
                logger.warn("[ClientIp] settings.json proxyIpAddresses 의 잘못된 항목을 건너뜀: {}", invalid);
            }
            this.proxyAddresses = ClientIp.normalize(raw);
            touched = true;
        }
        if (touched) apply("settings.json");
    }

    public void collectSettings(Map<String, Object> settings) {
        settings.put("proxyIpEnabled", proxyEnabled);
        settings.put("proxyIpAddresses", proxyAddresses);
    }

    public void collectApplicationProperties(Map<String, String> updates) {
        updates.put("security.proxy-ip.enabled", String.valueOf(proxyEnabled));
        updates.put("security.proxy-ip.addresses", proxyAddresses);
    }
}
