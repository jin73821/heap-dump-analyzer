package com.heapdump.analyzer.service;

import com.heapdump.analyzer.config.HeapDumpConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 동시 로그인 제한 ON/OFF 설정 (2026-12-14, S2-006 후속) — 시드·영속화 왕복(LLM_RAG.md 함정 40 의 5곳)·기본값 줄.
 */
class ConcurrentLoginConfigServiceTest {

    private static ConcurrentLoginConfigService service(boolean seed) {
        HeapDumpConfig config = Mockito.mock(HeapDumpConfig.class);
        Mockito.when(config.isConcurrentLoginLimit()).thenReturn(seed);
        ConcurrentLoginConfigService s = new ConcurrentLoginConfigService(config);
        s.init();
        return s;
    }

    @Test
    @DisplayName("기동 시드는 HeapDumpConfig(@Value) 값을 따른다 — 기본 꺼짐")
    void seedsFromConfig() {
        assertFalse(service(false).isEnabled());
        assertTrue(service(true).isEnabled());
    }

    @Test
    @DisplayName("settings.json · application.properties 로 내보낸 값이 다음 기동에 그대로 돌아온다")
    void roundTrip() {
        ConcurrentLoginConfigService a = service(false);
        a.setEnabled(true);

        Map<String, Object> settings = new LinkedHashMap<>();
        a.collectSettings(settings);
        Map<String, String> props = new LinkedHashMap<>();
        a.collectApplicationProperties(props);
        assertEquals(Map.of("concurrentLoginLimit", true), settings);
        assertEquals(Map.of("security.session.concurrent-login-limit", "true"), props);

        ConcurrentLoginConfigService b = service(false);
        b.applyFromSettings(settings);
        assertTrue(b.isEnabled());
    }

    @Test
    @DisplayName("settings.json 에 키가 없으면 시드 값을 지킨다 (도입 전 settings.json)")
    void missingKeyKeepsSeed() {
        ConcurrentLoginConfigService s = service(true);
        s.applyFromSettings(Map.of("accountLockoutEnabled", true));
        assertTrue(s.isEnabled());
    }

    @Test
    @DisplayName("application.properties 에 기본값 줄이 있다 — 동기화는 있는 줄만 바꾼다")
    void defaultLineExists() throws IOException {
        String props = Files.readString(Path.of("src/main/resources/application.properties"));
        // 값은 보지 않는다 — 화면에서 켜면 동기화가 이 파일(운영 사본)의 줄을 true 로 바꾼다(2026-12-14 실제로 켬).
        // 지켜야 할 것은 '동기화가 바꿀 줄이 있다' 이고, 기본값 false 는 아래 @Value 단언이 지킨다
        assertTrue(props.matches("(?s).*\nsecurity\\.session\\.concurrent-login-limit=(true|false)\n.*"));
        // @Value 기본값도 같은 키·같은 값이어야 properties 줄이 없는 외부 설정에서도 꺼짐으로 뜬다
        String cfg = Files.readString(Path.of("src/main/java/com/heapdump/analyzer/config/HeapDumpConfig.java"));
        assertTrue(cfg.contains("@Value(\"${security.session.concurrent-login-limit:false}\")"));
    }
}
