package com.heapdump.analyzer.util;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 클라이언트 IP — 신뢰 프록시가 보낸 헤더만 믿는다 (보안 조치 S1-011, 2026-12-12) + 프록시 IP 사용 ON/OFF (v2.7.13).
 */
class ClientIpTest {

    /** 대부분의 경우는 "켜짐 + 같은 호스트 프록시" 에서 본다 — 꺼짐은 따로 단언한다. */
    @BeforeEach
    void proxyOnForLoopback() {
        ClientIp.configure(true, "127.0.0.1, ::1");
    }

    @AfterEach
    void restoreDefault() {
        ClientIp.configure(false, "");
    }

    private static MockHttpServletRequest req(String remote, String... headerPairs) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setRemoteAddr(remote);
        for (int i = 0; i < headerPairs.length; i += 2) r.addHeader(headerPairs[i], headerPairs[i + 1]);
        return r;
    }

    @Test
    @DisplayName("신뢰하지 않는 주소에서 온 X-Forwarded-For 는 무시 — 헤더로 요청 제한·이력 IP 를 바꿀 수 없다")
    void untrustedRemoteIgnoresHeaders() {
        assertEquals("192.168.56.20", ClientIp.resolve(req("192.168.56.20",
                "X-Forwarded-For", "1.2.3.4", "X-Real-IP", "5.6.7.8", "WL-Proxy-Client-IP", "9.9.9.9")));
    }

    @Test
    @DisplayName("같은 호스트 프록시의 XFF — 오른쪽부터 신뢰 프록시가 아닌 첫 주소")
    void trustedLoopbackUsesRightmostUntrusted() {
        assertEquals("10.20.30.40", ClientIp.resolve(req("127.0.0.1", "X-Forwarded-For", "6.6.6.6, 10.20.30.40")),
                "왼쪽 6.6.6.6 은 클라이언트가 보낸 값 — 프록시가 붙인 마지막 값을 쓴다");
        assertEquals("10.20.30.40", ClientIp.resolve(req("0:0:0:0:0:0:0:1", "X-Forwarded-For", "10.20.30.40")),
                "Tomcat 의 IPv6 루프백 표기도 ::1 과 같다");
    }

    @Test
    @DisplayName("다단 프록시 — 설정한 CIDR 의 프록시는 건너뛴다")
    void multiHopWithCidr() {
        assertTrue(ClientIp.configure(true, "127.0.0.1, 10.0.0.0/8").isEmpty());
        assertEquals("172.16.5.5", ClientIp.resolve(req("10.1.1.1",
                "X-Forwarded-For", "8.8.8.8, 172.16.5.5, 10.9.9.9")));
        assertEquals("10.0.0.7", ClientIp.resolve(req("10.1.1.1", "X-Forwarded-For", "10.0.0.7, 10.9.9.9")),
                "사슬 전체가 신뢰 프록시면 맨 왼쪽");
    }

    @Test
    @DisplayName("모양이 깨진 값 — 거기서 멈추고 직접 연결 주소(줄바꿈·이름·unknown 은 통과 못 함)")
    void malformedChainFallsBackToRemote() {
        assertEquals("127.0.0.1", ClientIp.resolve(req("127.0.0.1", "X-Forwarded-For", "1.2.3.4, evil\r\nINJECTED")));
        assertEquals("127.0.0.1", ClientIp.resolve(req("127.0.0.1", "X-Forwarded-For", "unknown")));
        assertEquals("127.0.0.1", ClientIp.resolve(req("127.0.0.1", "X-Real-IP", "attacker.example")));
        assertEquals("127.0.0.1", ClientIp.resolve(req("127.0.0.1", "X-Forwarded-For", "999.1.1.1")));
    }

    @Test
    @DisplayName("XFF 가 없으면 신뢰 프록시의 X-Real-IP·WebLogic 헤더")
    void singleValueHeaders() {
        assertEquals("3.3.3.3", ClientIp.resolve(req("127.0.0.1", "X-Real-IP", "3.3.3.3")));
        assertEquals("4.4.4.4", ClientIp.resolve(req("127.0.0.1", "WL-Proxy-Client-IP", "4.4.4.4")));
        assertEquals("127.0.0.1", ClientIp.resolve(req("127.0.0.1")));
    }

    @Test
    @DisplayName("리터럴 정규화 — IPv4 포트·IPv6 대괄호는 벗기고, 이름은 DNS 조회 없이 거부")
    void literalNormalization() {
        assertEquals("1.2.3.4", ClientIp.literal("1.2.3.4:5678"));
        assertEquals("2001:db8::1", ClientIp.literal("[2001:db8::1]"));
        assertNull(ClientIp.literal("localhost"));
        assertNull(ClientIp.literal(""));
        assertNull(ClientIp.literal(null));
    }

    @Test
    @DisplayName("설정 — 잘못된 항목은 돌려주고 나머지만 적용, 빈 설정이면 아무 헤더도 믿지 않는다")
    void configure() {
        assertEquals(List.of("not-an-ip", "10.0.0.0/40"), ClientIp.configure(true, "10.1.2.3, not-an-ip, 10.0.0.0/40"));
        assertTrue(ClientIp.isTrusted("10.1.2.3"));
        assertFalse(ClientIp.isTrusted("127.0.0.1"), "목록을 바꾸면 이전 목록은 사라진다");
        ClientIp.configure(true, "");
        assertEquals("127.0.0.1", ClientIp.resolve(req("127.0.0.1", "X-Forwarded-For", "1.2.3.4")));
    }

    @Test
    @DisplayName("프록시 IP 사용 OFF — 등록한 프록시에서 온 요청이어도 헤더를 무시한다(v2.7.13 기본값)")
    void disabledIgnoresHeadersEvenFromListedProxy() {
        ClientIp.configure(false, "127.0.0.1, 10.0.0.0/8");
        assertFalse(ClientIp.isProxyEnabled());
        assertEquals("127.0.0.1", ClientIp.resolve(req("127.0.0.1", "X-Forwarded-For", "10.20.30.40")));
        assertEquals("10.1.1.1", ClientIp.resolve(req("10.1.1.1", "X-Real-IP", "3.3.3.3")));
        ClientIp.configure(true, "127.0.0.1, 10.0.0.0/8");
        assertEquals("10.20.30.40", ClientIp.resolve(req("127.0.0.1", "X-Forwarded-For", "10.20.30.40")),
                "같은 목록으로 켜면 헤더를 쓴다");
    }

    @Test
    @DisplayName("모든 주소(/0)는 프록시로 받지 않는다 — 누구나 헤더로 IP 를 지어내던 종전 동작이 된다")
    void zeroPrefixRejected() {
        assertEquals(List.of("0.0.0.0/0", "::/0"), ClientIp.configure(true, "0.0.0.0/0, ::/0"));
        assertEquals("8.8.8.8", ClientIp.resolve(req("8.8.8.8", "X-Forwarded-For", "1.2.3.4")));
    }

    @Test
    @DisplayName("저장값 정규화 — 유효한 항목만 남겨 쉼표+공백으로 잇는다(줄바꿈이 든 값은 남지 않는다)")
    void normalize() {
        assertEquals("10.1.2.3, 10.1.2.0/24", ClientIp.normalize(" 10.1.2.3 ,,10.1.2.0/24 , "));
        assertEquals("10.1.2.3", ClientIp.normalize("10.1.2.3, 10.0.0.1\nspring.datasource.url=evil"));
        assertEquals(2, ClientIp.countEntries("10.1.2.3, ::1, bogus"));
        assertEquals(List.of("bogus"), ClientIp.invalidEntries("10.1.2.3, bogus"));
        assertEquals("", ClientIp.normalize(null));
    }
}
