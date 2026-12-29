package com.heapdump.analyzer.service;

import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.repository.LlmGuardRuleRepository;
import com.heapdump.analyzer.service.llmguard.LlmGuardLogService;
import com.heapdump.analyzer.service.llmguard.LlmGuardService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 모델 목록과 모델 세대별 요청·응답 규칙 (2026-12-25, LLM_RAG.md 함정 148).
 *
 * <p>방어 대상: 목록만 새 모델로 바꾸면 ① Claude 5 세대는 thinking 블록이 앞에 와서 결과가 "null" 이 되고
 * ② OpenAI 추론 모델은 {@code max_tokens} 를 400 으로 거부한다.
 */
class LlmModelCatalogTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    /** 실제 응답 모양 — 추론 내용은 비어 오고 본문이 두 조각으로 나뉠 수 있다. */
    private static final String CLAUDE_THINKING_FIRST =
            "{\"content\":[{\"type\":\"thinking\",\"thinking\":\"\",\"signature\":\"s\"},"
            + "{\"type\":\"text\",\"text\":\"{\\\"summary\\\":\\\"누수\\\",\"},"
            + "{\"type\":\"text\",\"text\":\"\\\"severity\\\":\\\"High\\\"}\"}],\"stop_reason\":\"end_turn\"}";
    private static final String OPENAI =
            "{\"choices\":[{\"message\":{\"content\":\"{\\\"summary\\\":\\\"누수\\\",\\\"severity\\\":\\\"High\\\"}\"}}]}";

    private HttpServer server;
    private volatile String response;
    private final List<String> bodies = Collections.synchronizedList(new ArrayList<>());
    private LlmConfigService llm;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            bodies.add(body);
            String text = body.contains("\"stream\":true") ? "data: [DONE]\n\n" : response;
            byte[] out = text.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, out.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(out); }
        });
        server.start();

        HeapDumpConfig config = new HeapDumpConfig();
        ReflectionTestUtils.setField(config, "llmTimeoutConnectSeconds", 5);
        ReflectionTestUtils.setField(config, "llmTimeoutReadSeconds", 10);
        ReflectionTestUtils.setField(config, "llmMaxInputTokens", 8000);
        ReflectionTestUtils.setField(config, "llmMaxOutputTokens", 4000);
        ReflectionTestUtils.setField(config, "llmSslVerify", true);
        LlmRateLimitService rl = new LlmRateLimitService(config);
        rl.setLlmRateLimit(false, 0, 0, 0, 0);
        LlmGuardRuleRepository repo = Mockito.mock(LlmGuardRuleRepository.class);
        Mockito.when(repo.findAllByOrderBySortOrderAscIdAsc()).thenReturn(Collections.emptyList());
        LlmGuardService guard = new LlmGuardService(config, repo, Mockito.mock(LlmGuardLogService.class));
        guard.init();
        llm = new LlmConfigService(config, rl, guard);
        llm.init();
        llm.setLlmEnabled(true);
    }

    @AfterEach
    void tearDown() { server.stop(0); }

    private void use(String provider, String model, String response) {
        String path = "claude".equals(provider) ? "/v1/messages" : "/v1/chat/completions";
        llm.setLlmConfig(provider, "http://127.0.0.1:" + server.getAddress().getPort() + path, model, 8000, 4000);
        llm.setLlmApiKey("test-key");
        this.response = response;
    }

    /** 다섯 호출 경로를 모두 돌리고 요청 본문을 돌려준다(연결 테스트가 첫 번째). */
    private List<JsonNode> callAll() {
        List<Map<String, String>> msgs = List.of(Map.of("role", "user", "content", "안녕"));
        assertEquals(true, llm.testLlmConnection().get("success"));
        llm.callLlmAnalysis("JSON");
        llm.callLlmChat(msgs, "sys");
        llm.callLlmChatStream(msgs, "sys", c -> {}, (t, ms) -> {}, (c, m) -> fail(c + " " + m));
        llm.callLlmChatStream(msgs, "sys", List.of(Map.of("mediaType", "image/png", "data", "AAAA")),
                c -> {}, (t, ms) -> {}, (c, m) -> fail(c + " " + m));
        assertEquals(5, bodies.size());
        List<JsonNode> out = new ArrayList<>();
        for (String b : bodies) out.add(JSON.readTree(b));
        return out;
    }

    @Test
    @DisplayName("GPT 는 다섯 경로 모두 max_completion_tokens 만 보낸다")
    void gptUsesMaxCompletionTokens() {
        use("gpt", "gpt-6-luna", OPENAI);
        List<JsonNode> sent = callAll();
        for (JsonNode n : sent) {
            assertFalse(n.has("max_tokens"), n.toString());
            assertTrue(n.has("max_completion_tokens"), n.toString());
        }
        assertEquals(1024, sent.get(0).get("max_completion_tokens").asInt());
        for (JsonNode n : sent.subList(1, 5)) assertEquals(8000, n.get("max_completion_tokens").asInt());
    }

    @Test
    @DisplayName("Claude·Genspark·Custom 은 max_tokens 를 유지하고 추론 모델은 8,000 이상")
    void othersKeepMaxTokens() {
        for (String[] c : new String[][]{{"claude", "claude-sonnet-5-6", "8000"}, {"claude", "claude-sonnet-4-6", "4000"},
                {"genspark", "gpt-6.2-sol", "8000"}, {"custom", "share-gpt-oss-120b", "4000"}}) {
            bodies.clear();
            use(c[0], c[1], "claude".equals(c[0]) ? CLAUDE_THINKING_FIRST : OPENAI);
            List<JsonNode> sent = callAll();
            for (JsonNode n : sent) assertFalse(n.has("max_completion_tokens"), n.toString());
            for (JsonNode n : sent.subList(1, 5)) {
                assertEquals(Integer.parseInt(c[2]), n.get("max_tokens").asInt(), c[1]);
            }
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("thinking 블록이 먼저 와도 본문을 읽고, 본문이 없으면 빈 응답으로 처리한다")
    void readsTextAfterThinking() {
        use("claude", "claude-opus-5-6", CLAUDE_THINKING_FIRST);
        Map<String, Object> r = llm.callLlmAnalysis("JSON");
        assertEquals(true, r.get("success"), r.toString());
        assertEquals("High", ((Map<String, Object>) r.get("data")).get("severity"));

        List<Map<String, String>> msgs = List.of(Map.of("role", "user", "content", "안녕"));
        for (String empty : new String[]{
                "{\"content\":[{\"type\":\"thinking\",\"thinking\":\"\"}],\"stop_reason\":\"max_tokens\"}",
                "{\"content\":[],\"stop_reason\":\"refusal\"}",
                "{\"choices\":[{\"message\":{\"content\":null}}]}"}) {
            response = empty;
            assertEquals("EMPTY_RESPONSE", llm.callLlmAnalysis("JSON").get("errorCode"), empty);
            assertEquals("EMPTY_RESPONSE", llm.callLlmChat(msgs, "sys").get("errorCode"), empty);
        }
    }

    @Test
    @DisplayName("추론 모델 판정")
    void reasoning() {
        for (String m : Arrays.asList("gpt-5", "gpt-5.4-mini", "gpt-6.3-astra", "gpt-6-luna", "o3", "o4-mini",
                "claude-opus-5", "claude-opus-5-6", "claude-haiku-5-5", "claude-fable-5-2")) {
            assertTrue(LlmModelCatalog.isReasoningModel(m), m);
        }
        for (String m : Arrays.asList(null, "", "gpt-4o", "gpt-4.1", "gpt-oss-120b", "share-gpt-oss-120b",
                "claude-opus-4-8", "claude-sonnet-4-6", "claude-haiku-4-5")) {
            assertFalse(LlmModelCatalog.isReasoningModel(m), String.valueOf(m));
        }
    }

    @Test
    @DisplayName("설정 화면의 모델 목록이 서버 목록과 순서까지 같고, 종료된 모델이 없다")
    void screenMatchesCatalog() throws Exception {
        String html = new String(Files.readAllBytes(Paths.get("src/main/resources/templates/llm-settings.html")),
                StandardCharsets.UTF_8);
        String js = html.substring(html.indexOf("var _providerModels"), html.indexOf("var MODEL_DIRECT"));
        for (Map.Entry<String, List<String>> e : LlmModelCatalog.byProvider().entrySet()) {
            if (e.getValue().isEmpty()) continue;
            int from = js.indexOf("'" + e.getKey() + "': [");
            String block = js.substring(from, js.indexOf("\n    ]", from));
            List<String> screen = new ArrayList<>();
            Matcher m = Pattern.compile("value:'([^']+)'").matcher(block);
            while (m.find()) screen.add(m.group(1));
            assertEquals(e.getValue(), screen, e.getKey());
            assertEquals(screen.size(), new HashSet<>(screen).size(), e.getKey() + " 중복");
            for (String gone : Arrays.asList("gpt-4o", "gpt-4o-mini", "gpt-4-turbo", "gpt-5", "gpt-5-mini", "gpt-5-nano",
                    "gpt-5-codex", "gpt-5.2-codex", "gpt-5.3-codex", "claude-sonnet-4-5", "claude-opus-4-5")) {
                assertFalse(screen.contains(gone), e.getKey() + " 에 종료(예정) 모델 " + gone);
            }
        }
    }
}
