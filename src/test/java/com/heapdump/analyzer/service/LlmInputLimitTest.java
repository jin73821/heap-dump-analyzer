package com.heapdump.analyzer.service;

import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.repository.LlmGuardRuleRepository;
import com.heapdump.analyzer.service.llmguard.LlmGuardLogService;
import com.heapdump.analyzer.service.llmguard.LlmGuardService;
import com.heapdump.analyzer.util.LlmGuardContext;
import com.heapdump.analyzer.util.StreamCancelledException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** 채팅 입력 총량 상한과 연결 종료 (보안 조치 S8-005) — 가짜 LLM(JDK HttpServer)으로 세 경로를 실제 HTTP 로 돌린다. */
class LlmInputLimitTest {

    private static final int MAX_CHARS = 1000 * 4;
    private static final String PNG = "iVBORw0KGgo=";

    private HttpServer server;
    private final List<String> bodies = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger sentChunks = new AtomicInteger();
    private final CountDownLatch upstreamEnded = new CountDownLatch(1);
    private volatile boolean endless;
    private LlmConfigService llm;
    private LlmRateLimitService rl;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> { Thread t = new Thread(r); t.setDaemon(true); return t; }));
        server.createContext("/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            bodies.add(body);
            byte[] piece = "data: {\"choices\":[{\"delta\":{\"content\":\"ok \"}}]}\n\n".getBytes(StandardCharsets.UTF_8);
            if (!body.contains("\"stream\":true")) {
                byte[] out = "{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, out.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(out); }
                return;
            }
            ex.sendResponseHeaders(200, 0);
            try (OutputStream os = ex.getResponseBody()) {
                for (int i = 0; i < (endless ? 2000 : 1); i++) {
                    os.write(piece);
                    os.flush();
                    sentChunks.incrementAndGet();
                    if (endless) Thread.sleep(5);
                }
                os.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            } catch (IOException | InterruptedException e) {
                assertNotNull(e);   // 클라이언트가 끊었다 — 기대한 길
            } finally {
                upstreamEnded.countDown();
            }
        });
        server.start();

        HeapDumpConfig config = new HeapDumpConfig();
        ReflectionTestUtils.setField(config, "llmTimeoutConnectSeconds", 5);
        ReflectionTestUtils.setField(config, "llmTimeoutReadSeconds", 10);
        ReflectionTestUtils.setField(config, "llmSslVerify", true);
        rl = new LlmRateLimitService(config);
        rl.setLlmRateLimit(true, 100, 100, 1000, 1);   // 동시 1건 — 취소 뒤 자리를 돌려주는지 본다
        LlmGuardRuleRepository repo = Mockito.mock(LlmGuardRuleRepository.class);
        Mockito.when(repo.findAllByOrderBySortOrderAscIdAsc()).thenReturn(Collections.emptyList());
        LlmGuardService guard = new LlmGuardService(config, repo, Mockito.mock(LlmGuardLogService.class));
        guard.init();
        guard.setSettings(false, false, false);
        llm = new LlmConfigService(config, rl, guard);
        llm.init();
        llm.setLlmEnabled(true);
        llm.setLlmConfig("gpt", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions", "test-model", 1000, 100);
        llm.setLlmApiKey("test-key");
        llm.setLlmFileAttachEnabled(true);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        LlmGuardContext.clear();
    }

    private static Map<String, String> msg(String role, String content) { return Map.of("role", role, "content", content); }

    /** @return 오류 코드, 정상이면 "done" */
    private String stream(List<Map<String, String>> msgs, String sp, List<Map<String, Object>> atts) {
        AtomicReference<String> r = new AtomicReference<>();
        llm.callLlmChatStream(msgs, sp, atts, c -> { }, (t, ms) -> r.set("done"), (code, m) -> r.set(code));
        return r.get();
    }

    private static List<Map<String, Object>> image() { return List.of(Map.of("name", "a.png", "mediaType", "image/png", "data", PNG)); }

    @Test
    @DisplayName("시스템 프롬프트(context)·마지막 메시지가 상한을 넘으면 세 경로 모두 보내지 않는다")
    void rejectsOversized() {
        String big = "가".repeat(MAX_CHARS + 1);
        for (Object[] c : new Object[][]{{"q", big}, {big, "sp"}, {"a".repeat(MAX_CHARS / 2), "b".repeat(MAX_CHARS / 2 + 1)}}) {
            List<Map<String, String>> m = List.of(msg("user", (String) c[0]));
            assertEquals("INPUT_TOO_LONG", llm.callLlmChat(m, (String) c[1]).get("errorCode"));
            assertEquals("INPUT_TOO_LONG", stream(m, (String) c[1], null));
            assertEquals("INPUT_TOO_LONG", stream(m, (String) c[1], image()));
            assertTrue(llm.exceedsInputBudget((String) c[1], (String) c[0], null));
        }
        assertTrue(bodies.isEmpty(), "업스트림으로 나갔다");
        assertFalse(llm.exceedsInputBudget("sp", "q", image()), "이미지는 글자 수로 세지 않는다");
    }

    @Test
    @DisplayName("이력이 길면 앞에서부터 버리고, 남은 이력은 user 로 시작한다 — 이미지 경로도 같다")
    void dropsHistoryFromFront() {
        List<Map<String, String>> m = List.of(msg("user", "OLDQ" + "x".repeat(3000)), msg("assistant", "OLDA"),
                msg("user", "MIDQ"), msg("assistant", "MIDA"), msg("user", "LASTQ" + "y".repeat(1000)));
        assertEquals("done", stream(m, "SP", null));
        assertEquals("done", stream(m, "SP", image()));
        assertEquals(true, llm.callLlmChat(m, "SP").get("success"));
        assertEquals(3, bodies.size());
        for (String b : bodies) {
            assertFalse(b.contains("OLDQ") || b.contains("OLDA"), b.substring(0, 200));
            assertTrue(b.contains("MIDQ") && b.contains("MIDA") && b.contains("LASTQ"));
        }
    }

    @Test
    @DisplayName("텍스트 첨부도 총량에 넣는다")
    void textAttachmentCounts() {
        String b64 = Base64.getEncoder().encodeToString("z".repeat(MAX_CHARS).getBytes(StandardCharsets.UTF_8));
        List<Map<String, Object>> att = List.of(Map.of("name", "a.log", "mediaType", "text/plain", "data", b64));
        assertTrue(llm.exceedsInputBudget("sp", "q", att));
        assertEquals("INPUT_TOO_LONG", stream(List.of(msg("user", "q")), "sp", att));
    }

    @Test
    @DisplayName("받는 쪽이 끊기면 업스트림을 바로 끊고 동시 실행 자리를 돌려준다 — onDone·onError 는 부르지 않는다")
    void cancelStopsUpstream() throws Exception {
        endless = true;
        AtomicInteger seen = new AtomicInteger();
        assertThrows(StreamCancelledException.class, () -> llm.callLlmChatStream(List.of(msg("user", "q")), "sp",
                c -> { if (seen.incrementAndGet() == 3) throw new StreamCancelledException(new IOException("gone")); },
                (t, ms) -> fail("onDone"), (code, m) -> fail("onError " + code)));
        assertEquals(3, seen.get());
        assertTrue(upstreamEnded.await(5, TimeUnit.SECONDS), "업스트림이 계속 보내고 있다");
        assertTrue(sentChunks.get() < 1000, "끝까지 받았다: " + sentChunks.get());
        endless = false;
        assertEquals("done", stream(List.of(msg("user", "q")), "sp", null), "동시 1건 제한인데 자리가 안 돌아왔다");
        endless = true;
        assertThrows(StreamCancelledException.class, () -> llm.callLlmChatStream(List.of(msg("user", "q")), "sp", image(),
                c -> { throw new StreamCancelledException(new IOException("gone")); }, (t, ms) -> fail("onDone"), (code, m) -> fail("onError " + code)));
    }

    @Test
    @DisplayName("연결 실패 문구 — 주소는 ADMIN 이 아니면 나가지 않는다(S6-006)")
    void connectErrorHidesAddress() {
        server.stop(0);
        int port = server.getAddress().getPort();
        String error = String.valueOf(llm.callLlmChat(List.of(msg("user", "q")), "sp").get("error"));
        assertFalse(error.contains("127.0.0.1") || error.contains(String.valueOf(port)) || error.contains("refused"), error);
    }
}
