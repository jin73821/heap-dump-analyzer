package com.heapdump.analyzer.config;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.heapdump.analyzer.util.ClientIp;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.web.csrf.MissingCsrfTokenException;
import org.springframework.session.web.http.CookieSerializer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 보안 조치 S2-006 (2026-12-13) — 세션 쿠키 Secure 속성은 {@code application.properties} 로만 정한다.
 * <ul>
 *   <li>false(기본)는 종전과 같다 — https 로 직접 받은 요청에만 Secure.</li>
 *   <li>true 는 항상 Secure.</li>
 *   <li>화면·API·settings.json 으로 바꾸는 길을 다시 만들지 않는다(사용자 결정 — 잘못 켜면 아무도 로그인할 수 없다, 함정 105).</li>
 *   <li>켜진 서버에 http 로 들어와 CSRF 로 막히면 원인을 WARN 으로 남긴다.</li>
 * </ul>
 */
class SessionCookieSecureTest {

    @AfterEach
    void resetClientIp() {
        ClientIp.configure(false, "");
    }

    private static String setCookie(CookieSerializer ser, MockHttpServletRequest req) {
        MockHttpServletResponse res = new MockHttpServletResponse();
        ser.writeCookieValue(new CookieSerializer.CookieValue(req, res, "abc"));
        return res.getHeader("Set-Cookie");
    }

    @Nested
    @DisplayName("직렬화기")
    class Serializer {
        @Test
        @DisplayName("false: http 요청엔 Secure 없음, https 로 직접 받은 요청엔 Secure — 쿠키 모양은 종전 그대로")
        void offFollowsRequest() {
            CookieSerializer ser = new SessionCookieConfig().cookieSerializer(false);
            String http = setCookie(ser, new MockHttpServletRequest());
            assertFalse(http.contains("Secure"), http);
            assertTrue(http.startsWith("SESSION="), http);
            assertTrue(http.contains("HttpOnly") && http.contains("SameSite=Lax") && http.contains("Path=/"), http);

            MockHttpServletRequest https = new MockHttpServletRequest();
            https.setSecure(true);
            assertTrue(setCookie(ser, https).contains("Secure"), "false 는 '붙이지 않음' 이 아니라 '요청을 따름' 이다");
        }

        @Test
        @DisplayName("true: http 요청이라도 Secure")
        void onAlwaysSecure() {
            CookieSerializer ser = new SessionCookieConfig().cookieSerializer(true);
            assertTrue(setCookie(ser, new MockHttpServletRequest()).contains("Secure"));
        }

        @Test
        @DisplayName("읽기는 SESSION 쿠키 값을 그대로 돌려준다")
        void readsCookie() {
            CookieSerializer ser = new SessionCookieConfig().cookieSerializer(true);
            MockHttpServletRequest req = new MockHttpServletRequest();
            req.setCookies(new jakarta.servlet.http.Cookie("SESSION",
                    java.util.Base64.getEncoder().encodeToString("sid-1".getBytes())));
            assertEquals(List.of("sid-1"), ser.readCookieValues(req));
        }
    }

    @Nested
    @DisplayName("https 판정 (ClientIp.isHttps)")
    class HttpsDetection {
        @Test
        @DisplayName("직접 TLS 는 https, 평문은 아님")
        void direct() {
            MockHttpServletRequest r = new MockHttpServletRequest();
            assertFalse(ClientIp.isHttps(r));
            r.setSecure(true);
            assertTrue(ClientIp.isHttps(r));
        }

        @Test
        @DisplayName("X-Forwarded-Proto 는 프록시 IP 사용이 켜져 있고 등록한 프록시가 보낼 때만 믿는다")
        void forwardedProtoOnlyFromTrustedProxy() {
            MockHttpServletRequest r = new MockHttpServletRequest();
            r.setRemoteAddr("10.1.2.3");
            r.addHeader("X-Forwarded-Proto", "https");
            assertFalse(ClientIp.isHttps(r), "프록시 IP 사용 꺼짐");

            ClientIp.configure(true, "10.9.9.9");
            assertFalse(ClientIp.isHttps(r), "등록하지 않은 주소의 헤더");

            ClientIp.configure(true, "10.1.2.0/24");
            assertTrue(ClientIp.isHttps(r));

            MockHttpServletRequest chain = new MockHttpServletRequest();
            chain.setRemoteAddr("10.1.2.3");
            chain.addHeader("X-Forwarded-Proto", "http, https");
            assertFalse(ClientIp.isHttps(chain), "브라우저 쪽(맨 왼쪽)이 http");
        }
    }

    @Nested
    @DisplayName("켜진 서버에 http 로 들어와 로그인이 막힐 때의 로그 (함정 105)")
    class LockoutHint {
        private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
        private final Logger securityLogger = (Logger) LoggerFactory.getLogger(SecurityConfig.class);

        @AfterEach
        void detach() {
            securityLogger.detachAppender(logs);
        }

        private List<ILoggingEvent> deny(boolean secureCookie, boolean https) throws IOException {
            logs.list.clear();
            logs.start();
            securityLogger.addAppender(logs);
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/login");
            req.setRemoteAddr("192.168.56.20");
            req.setSecure(https);
            MockHttpServletResponse res = new MockHttpServletResponse();
            SecurityConfig.onAccessDenied(req, res, new MissingCsrfTokenException("none"), null, secureCookie);
            assertEquals("/login?error=expired", res.getRedirectedUrl(), "화면 동작은 종전 그대로");
            return List.copyOf(logs.list);
        }

        @Test
        @DisplayName("Secure 켜짐 + http → 일반 만료 로그에 더해 원인 WARN(설정 키·끄는 법)")
        void warnsWhenSecureOverHttp() throws IOException {
            List<ILoggingEvent> lines = deny(true, false);
            assertEquals(2, lines.size(), lines.toString());
            ILoggingEvent warn = lines.get(1);
            assertEquals(Level.WARN, warn.getLevel());
            String msg = warn.getFormattedMessage();
            assertTrue(msg.contains("hint=secure-cookie-over-http") && msg.contains("security.session.secure-cookie=true"), msg);
            assertTrue(msg.contains("ip=192.168.56.20"), msg);
        }

        @Test
        @DisplayName("Secure 꺼짐이거나 https 요청이면 종전대로 INFO 한 줄")
        void quietOtherwise() throws IOException {
            assertEquals(1, deny(false, false).size());
            assertEquals(1, deny(true, true).size());
        }
    }

    @Nested
    @DisplayName("application.properties 로만 정한다 (사용자 결정 12-13)")
    class PropertiesOnly {
        @Test
        @DisplayName("기본값 줄이 있고, settings.json·properties 동기화(함정 40)와 화면·API 어디에도 연결돼 있지 않다")
        void notARuntimeSetting() throws IOException {
            assertTrue(Files.readString(Path.of("src/main/resources/application.properties"))
                    .contains("\nsecurity.session.secure-cookie=false\n"));
            String svc = Files.readString(Path.of("src/main/java/com/heapdump/analyzer/service/HeapDumpAnalyzerService.java"));
            assertFalse(svc.contains("sessionSecureCookie") || svc.contains("secure-cookie"),
                    "settings.json 복원·동기화에 넣으면 화면 밖의 값이 기동 때 properties 를 덮는다");
            try (Stream<Path> files = Stream.concat(
                    Files.walk(Path.of("src/main/java/com/heapdump/analyzer/controller")),
                    Files.walk(Path.of("src/main/resources/templates")))) {
                List<String> hits = files.filter(Files::isRegularFile).filter(p -> {
                    try {
                        String s = Files.readString(p);
                        return s.contains("session-cookie") || s.contains("secureCookie") || s.contains("SecureCookie");
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                }).map(Path::toString).collect(Collectors.toList());
                assertEquals(List.of(), hits, "Secure 쿠키를 바꾸는 화면·API 를 다시 만들지 않는다(함정 105)");
            }
        }
    }
}
