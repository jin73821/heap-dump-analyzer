package com.heapdump.analyzer.service;

import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.util.ClientIp;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 프록시 IP 사용 ON/OFF 설정 (2026-12-12 v2.7.13) — 시드·영속화 왕복·{@link ClientIp} 적용·저장 전 검사.
 */
class ClientIpConfigServiceTest {

    @AfterEach
    void reset() {
        ClientIp.configure(false, "");
    }

    private static ClientIpConfigService service(boolean enabled, String addresses) {
        HeapDumpConfig config = Mockito.mock(HeapDumpConfig.class);
        Mockito.when(config.isProxyIpEnabled()).thenReturn(enabled);
        Mockito.when(config.getProxyIpAddresses()).thenReturn(addresses);
        ClientIpConfigService s = new ClientIpConfigService(config);
        s.init();
        return s;
    }

    private static String resolve(String remote, String xff) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setRemoteAddr(remote);
        r.addHeader("X-Forwarded-For", xff);
        return ClientIp.resolve(r);
    }

    @Test
    @DisplayName("기본(꺼짐) — 기동 시드가 ClientIp 에 들어가 프록시 헤더를 무시한다")
    void defaultOffIgnoresHeaders() {
        ClientIpConfigService s = service(false, "");
        assertFalse(s.isProxyEnabled());
        assertEquals("", s.getProxyAddresses());
        assertEquals("127.0.0.1", resolve("127.0.0.1", "10.9.9.9"));
    }

    @Test
    @DisplayName("application.properties 시드(켜짐 + 목록) — 잘못된 항목은 빼고 적용")
    void seedFromProperties() {
        ClientIpConfigService s = service(true, "10.1.2.3, bogus, 10.1.2.0/24");
        assertTrue(s.isProxyEnabled());
        assertEquals("10.1.2.3, 10.1.2.0/24", s.getProxyAddresses());
        assertEquals("172.16.0.5", resolve("10.1.2.3", "172.16.0.5"));
        assertEquals("10.2.0.1", resolve("10.2.0.1", "172.16.0.5"), "목록 밖에서 온 헤더는 무시");
    }

    @Test
    @DisplayName("화면 변경 → ClientIp 즉시 적용, 끌 때도 목록은 남는다")
    void setPolicyAppliesImmediately() {
        ClientIpConfigService s = service(false, "");
        s.setPolicy(true, "10.1.2.3");
        assertEquals("172.16.0.5", resolve("10.1.2.3", "172.16.0.5"));
        s.setPolicy(false, "10.1.2.3");
        assertEquals("10.1.2.3", resolve("10.1.2.3", "172.16.0.5"));
        assertEquals("10.1.2.3", s.getProxyAddresses(), "껐다 켜도 등록한 주소가 남아 있어야 한다");
    }

    @Test
    @DisplayName("settings.json 왕복 — collect → apply 로 같은 상태, application.properties 키 2개")
    void persistenceRoundTrip() {
        ClientIpConfigService a = service(false, "");
        a.setPolicy(true, "10.1.2.3, 10.1.2.0/24");
        Map<String, Object> settings = new LinkedHashMap<>();
        a.collectSettings(settings);
        Map<String, String> props = new LinkedHashMap<>();
        a.collectApplicationProperties(props);
        assertEquals(2, settings.size());
        assertEquals(2, props.size(), "settings.json 항목 수와 properties 항목 수가 같아야 한다(함정 40)");
        assertEquals("true", props.get("security.proxy-ip.enabled"));
        assertEquals("10.1.2.3, 10.1.2.0/24", props.get("security.proxy-ip.addresses"));

        ClientIp.configure(false, "");
        ClientIpConfigService b = service(false, "");
        b.applyFromSettings(settings);
        assertTrue(b.isProxyEnabled());
        assertEquals("10.1.2.3, 10.1.2.0/24", b.getProxyAddresses());
        assertEquals("172.16.0.5", resolve("10.1.2.5", "172.16.0.5"), "복원한 값이 ClientIp 에도 들어가야 한다");
    }

    @Test
    @DisplayName("settings.json 에 줄바꿈이 든 값 — 유효한 항목만 남아 properties 에 다른 줄을 끼워 넣지 못한다")
    void settingsValueCannotInjectPropertiesLine() {
        ClientIpConfigService s = service(false, "");
        Map<String, Object> saved = new LinkedHashMap<>();
        saved.put("proxyIpEnabled", true);
        saved.put("proxyIpAddresses", "10.1.2.3\nspring.datasource.url=jdbc:evil, 10.1.2.4");
        s.applyFromSettings(saved);
        Map<String, String> props = new LinkedHashMap<>();
        s.collectApplicationProperties(props);
        assertEquals("10.1.2.4", props.get("security.proxy-ip.addresses"));
        assertFalse(props.get("security.proxy-ip.addresses").contains("\n"));
    }

    @Test
    @DisplayName("저장 전 검사 — 켤 때 빈 목록·잘못된 항목·/0·개수·길이 초과는 사유를 돌려준다")
    void validate() {
        assertNull(ClientIpConfigService.validate(false, ""), "끌 때 빈 목록은 정상");
        assertNull(ClientIpConfigService.validate(true, "10.1.2.3, 10.1.2.0/24, ::1"));
        assertNotNull(ClientIpConfigService.validate(true, ""));
        assertNotNull(ClientIpConfigService.validate(true, "   "));
        assertTrue(ClientIpConfigService.validate(false, "10.1.2.3, nope").contains("nope"),
                "끌 때도 잘못된 항목은 막는다 — 켜는 순간 조용히 빠지지 않게");
        assertNotNull(ClientIpConfigService.validate(true, "0.0.0.0/0"));

        StringBuilder many = new StringBuilder();
        for (int i = 1; i <= ClientIpConfigService.MAX_ENTRIES + 1; i++) many.append("10.0.0.").append(i).append(',');
        assertTrue(ClientIpConfigService.validate(true, many.toString()).contains("최대"));
        assertTrue(ClientIpConfigService.validate(true, "1".repeat(ClientIpConfigService.MAX_INPUT_LENGTH + 1)).contains("너무 깁니다"));

        String withControl = ClientIpConfigService.validate(true, "10.1.2.3, bad\r\nX-Injected: 1");
        assertNotNull(withControl);
        assertFalse(withControl.contains("\n") || withControl.contains("\r"), "사유 문구에 제어문자가 남으면 안 된다");
    }
}
