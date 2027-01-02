package com.heapdump.analyzer.config;

import com.heapdump.analyzer.controller.AccountRequestController;
import com.heapdump.analyzer.controller.AiChatController;
import com.heapdump.analyzer.controller.GlobalExceptionHandler;
import com.heapdump.analyzer.service.AccountRequestService;
import com.heapdump.analyzer.util.ChatAttachments;
import org.apache.catalina.Context;
import org.apache.catalina.startup.Tomcat;
import org.apache.tomcat.util.descriptor.web.FilterDef;
import org.apache.tomcat.util.descriptor.web.FilterMap;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.context.support.GenericWebApplicationContext;
import org.springframework.web.filter.FormContentFilter;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;

/**
 * 요청 본문 상한 (보안 조치 S7-002, AUTH_SECURITY.md 함정 158).
 * 실제 Tomcat 에 앱과 같은 순서(본문 상한 → FormContentFilter → 컨트롤러)로 올려 비인증 계정 신청 API 를 부른다.
 */
class RequestBodyLimitFilterTest {

    @EnableWebMvc
    static class Mvc {}

    @TempDir static Path base;
    static Tomcat tomcat;
    static int port;
    static final AccountRequestService SERVICE = Mockito.mock(AccountRequestService.class);

    @BeforeAll
    static void start() throws Exception {
        Mockito.when(SERVICE.submit(any(), any(), any(), any(), any())).thenReturn(null);
        tomcat = new Tomcat();
        tomcat.setPort(0);
        tomcat.setBaseDir(base.toString());
        tomcat.getConnector();
        Context ctx = tomcat.addContext("", base.toString());
        GenericWebApplicationContext app = new GenericWebApplicationContext();
        new org.springframework.context.annotation.AnnotatedBeanDefinitionReader(app).register(Mvc.class, GlobalExceptionHandler.class);
        app.registerBean(AccountRequestController.class, () -> new AccountRequestController(SERVICE));
        Tomcat.addServlet(ctx, "app", new DispatcherServlet(app)).setLoadOnStartup(1);
        ctx.addServletMappingDecoded("/", "app");
        filter(ctx, "limit", new RequestBodyLimitFilter(() -> false));
        filter(ctx, "form", new FormContentFilter());
        ctx.addServletContainerInitializer((c, sc) -> { app.setServletContext(sc); app.refresh(); }, null);
        tomcat.start();
        port = tomcat.getConnector().getLocalPort();
    }

    static void filter(Context ctx, String name, jakarta.servlet.Filter f) {
        FilterDef d = new FilterDef();
        d.setFilterName(name);
        d.setFilter(f);
        ctx.addFilterDef(d);
        FilterMap m = new FilterMap();
        m.setFilterName(name);
        m.addURLPattern("/*");
        ctx.addFilterMap(m);
    }

    @AfterAll
    static void stop() throws Exception {
        if (tomcat != null) { tomcat.stop(); tomcat.destroy(); }
    }

    /** 본문을 직접 흘려보낸다 — 서버가 먼저 끊으면 보낸 만큼에서 멈추고 응답을 읽는다. */
    private static String send(String method, String uri, String type, long declared, long actual) throws IOException {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(10_000);
            OutputStream out = s.getOutputStream();
            out.write((method + " " + uri + " HTTP/1.1\r\nHost: x\r\nContent-Type: " + type + "\r\n"
                    + (declared >= 0 ? "Content-Length: " + declared : "Transfer-Encoding: chunked") + "\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            byte[] head = (type.contains("json") ? "{\"username\":\"" : "a=").getBytes(StandardCharsets.US_ASCII);
            byte[] block = new byte[8192];
            Arrays.fill(block, (byte) 'a');
            long sent = 0;
            try {
                while (sent < actual) {
                    byte[] b = sent == 0 ? head : block;
                    int n = (int) Math.min(b.length, actual - sent);
                    if (declared < 0) out.write((Integer.toHexString(n) + "\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.write(b, 0, n);
                    if (declared < 0) out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    sent += n;
                    if (s.getInputStream().available() > 0) break;
                }
            } catch (SocketException e) {
                // 서버가 연결을 닫았다 — 이미 온 응답을 읽는다
                assertTrue(sent < actual);
            }
            ByteArrayOutputStream got = new ByteArrayOutputStream();
            byte[] in = new byte[4096];
            int n;
            while ((n = s.getInputStream().read(in)) > 0) {
                got.write(in, 0, n);
                if (got.toString(StandardCharsets.UTF_8).contains("}")) break;
            }
            return got.toString(StandardCharsets.UTF_8);
        }
    }

    private static void assertTooLarge(String res) {
        assertTrue(res.startsWith("HTTP/1.1 413"), res);
        assertTrue(res.contains("BODY_TOO_LARGE") && res.toLowerCase().contains("connection: close"), res);
    }

    @Test
    @DisplayName("비인증 계정 신청 — 정상 본문은 그대로, 100MB 라고 밝힌 본문은 한 바이트도 받지 않고 413")
    void publicApiByContentLength() throws Exception {
        String ok = "{\"username\":\"u1\",\"password\":\"p\",\"displayName\":\"" + "가".repeat(100) + "\",\"reason\":\"" + "가".repeat(500) + "\"}";
        var res = java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(
                java.net.URI.create("http://127.0.0.1:" + port + "/api/account-requests")).header("Content-Type", "application/json")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(ok)).build(), java.net.http.HttpResponse.BodyHandlers.ofString());
        assertEquals(200, res.statusCode(), res.body());
        assertTooLarge(send("POST", "/api/account-requests", "application/json", 100L << 20, 0));
        // 경로를 인코딩해도 같은 상한
        assertTooLarge(send("POST", "/api/account-requ%65sts", "application/json", 20_000, 0));
    }

    @Test
    @DisplayName("길이를 밝히지 않은(chunked) 본문은 읽는 도중 끊고 413 — 컨트롤러·폼 필터 어느 쪽이 읽어도")
    void chunkedIsCutWhileReading() throws Exception {
        assertTooLarge(send("POST", "/api/account-requests", "application/json", -1, 50L << 20));
        assertTooLarge(send("PUT", "/api/x", "application/x-www-form-urlencoded", -1, 50L << 20));
        assertTooLarge(send("PUT", "/api/x", "application/x-www-form-urlencoded", 50L << 20, 0));
    }

    @Test
    @DisplayName("깨진 JSON 은 종전대로 400")
    void malformedJsonStays400() throws Exception {
        assertTrue(send("POST", "/api/account-requests", "application/json", 13, 13).startsWith("HTTP/1.1 400"));
    }

    private static long limit(String uri, String type, boolean attach) {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", uri);
        r.setContentType(type);
        return new RequestBodyLimitFilter(() -> attach).limitFor(r);
    }

    @Test
    @DisplayName("경로별 상한 — 채팅 첨부 합계가 base64 로 들어가고, 꺼져 있으면 줄어든다")
    void limitsPerPath() {
        String json = "application/json";
        assertEquals(RequestBodyLimitFilter.PUBLIC_MAX, limit("/api/account-requests", json, true));
        assertEquals(RequestBodyLimitFilter.DEFAULT_MAX, limit("/api/files/bulk-delete", json, true));
        assertEquals(RequestBodyLimitFilter.FORM_MAX, limit("/login", "application/x-www-form-urlencoded;charset=UTF-8", true));
        assertEquals(RequestBodyLimitFilter.CHAT_ATTACH_MAX, limit("/api/ai-chat/sessions/7/stream", json, true));
        assertEquals(RequestBodyLimitFilter.CHAT_MAX, limit("/api/ai-chat/sessions/7/stream", json, false));
        assertEquals(RequestBodyLimitFilter.CHAT_MAX, limit("/api/llm/chat", json, false));
        assertEquals(RequestBodyLimitFilter.CHAT_MAX, limit("/api/llm/chat/stream", json, false));
        assertEquals(RequestBodyLimitFilter.MEMO_MAX, limit("/api/account/memo", json, false));
        assertTrue(ChatAttachments.MAX_TOTAL_BYTES * 4 / 3 + 2 * RequestBodyLimitFilter.MB < RequestBodyLimitFilter.CHAT_ATTACH_MAX);
    }

    @Test
    @DisplayName("필터는 본문을 먼저 읽는 FormContentFilter 보다 앞에 있다")
    void runsBeforeFormContentFilter() {
        assertTrue(RequestBodyLimitConfig.ORDER < org.springframework.boot.servlet.filter.OrderedFormContentFilter.DEFAULT_ORDER);
    }

    @Test
    @DisplayName("SecurityConfig 가 로그인 없이 여는 POST API 는 모두 공개 상한을 받고, 채팅 경로는 실제 매핑과 같다")
    void pathsMatchTheApp() throws Exception {
        String src = Files.readString(Path.of("src/main/java/com/heapdump/analyzer/config/SecurityConfig.java"));
        Set<String> open = new TreeSet<>();
        Matcher m = Pattern.compile("requestMatchers\\(([^;]*?)\\)\\.permitAll\\(\\)").matcher(src);
        while (m.find()) {
            Matcher p = Pattern.compile("\"(/api/[^\"]+)\"").matcher(m.group(1).substring(Math.max(0, m.group(1).lastIndexOf("requestMatchers("))));
            while (p.find()) open.add(p.group(1));
        }
        assertEquals(new TreeSet<>(Arrays.asList(RequestBodyLimitFilter.PUBLIC_JSON_PATHS)), open);
        assertTrue(Arrays.stream(AiChatController.class.getDeclaredMethods()).map(x -> x.getAnnotation(PostMapping.class))
                .filter(java.util.Objects::nonNull).flatMap(a -> Arrays.stream(a.value()))
                .anyMatch(v -> v.replaceAll("\\{[^}]+}", "*").equals(RequestBodyLimitFilter.SESSION_CHAT_PATH)));
    }
}
