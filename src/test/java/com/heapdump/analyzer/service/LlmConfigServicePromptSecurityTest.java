package com.heapdump.analyzer.service;

import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.service.llmguard.LlmGuardLogService;
import com.heapdump.analyzer.service.llmguard.LlmGuardService;
import com.heapdump.analyzer.service.promptsecurity.FakePromptSecurity;
import com.heapdump.analyzer.service.promptsecurity.PromptSecurityService;
import com.heapdump.analyzer.service.promptsecurity.PsMode;
import com.heapdump.analyzer.util.LlmGuardContext;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 사내 Prompt Security 가 {@link LlmConfigService} 게이트(모든 LLM 호출)에서 정확히 걸리는지 —
 * 가짜 LLM·가짜 PS 둘 다 JDK HttpServer 로 실제 HTTP 를 돌린다.
 *
 * <p>방어 대상: ① PS 가 막은·가린 프롬프트 원문이 업스트림에 가는 것 ② PROTECT 스트림에서 검사 전 원문 조각이
 * 화면으로 새는 것 ③ 채팅 1턴에 같은 프롬프트를 두 번 검사하는 것(표지) ④ 분석 프롬프트의 검사하지 않은 꼬리가 가는 것.
 */
class LlmConfigServicePromptSecurityTest {

    private static final String STREAM_TEXT = "담당자 abcde@corp.com 에게 연락하세요. 캐시 누수를 점검하세요. "
            + "이 문장은 여러 조각으로 나뉘어 스트리밍되도록 충분히 길게 만든 채움 문장입니다. 끝.";

    private HttpServer llmServer;
    private FakePromptSecurity fake;
    private final List<String> llmBodies = Collections.synchronizedList(new ArrayList<>());
    private LlmConfigService llm;
    private LlmGuardService guard;
    private PromptSecurityService ps;

    @BeforeEach
    void setUp() throws Exception {
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.createContext("/v1/chat/completions", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            llmBodies.add(body);
            byte[] out;
            if (body.contains("\"stream\":true")) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < STREAM_TEXT.length(); i += 6) {
                    String piece = STREAM_TEXT.substring(i, Math.min(STREAM_TEXT.length(), i + 6));
                    sb.append("data: {\"choices\":[{\"delta\":{\"content\":\"").append(piece).append("\"}}]}\n\n");
                }
                sb.append("data: [DONE]\n\n");
                out = sb.toString().getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "text/event-stream");
            } else {
                String content = body.contains("순수 JSON")
                        ? "{\\\"summary\\\":\\\"담당 abcde@corp.com\\\",\\\"severity\\\":\\\"High\\\"}"
                        : STREAM_TEXT;
                out = ("{\"choices\":[{\"message\":{\"content\":\"" + content + "\"}}]}").getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
            }
            ex.sendResponseHeaders(200, out.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(out); }
        });
        llmServer.start();
        fake = new FakePromptSecurity();

        HeapDumpConfig config = new HeapDumpConfig();
        ReflectionTestUtils.setField(config, "llmTimeoutConnectSeconds", 5);
        ReflectionTestUtils.setField(config, "llmTimeoutReadSeconds", 10);
        ReflectionTestUtils.setField(config, "llmMaxInputTokens", 8000);
        ReflectionTestUtils.setField(config, "llmMaxOutputTokens", 2000);
        ReflectionTestUtils.setField(config, "llmSslVerify", true);
        LlmRateLimitService rl = new LlmRateLimitService(config);
        rl.setLlmRateLimit(false, 0, 0, 0, 0);

        LlmGuardLogService logService = Mockito.mock(LlmGuardLogService.class);
        ps = new PromptSecurityService(config, logService);
        ReflectionTestUtils.setField(ps, "filePollIntervalMs", 20L);
        applyPs(PsMode.PROTECT, true, fake.protectUrl());
        guard = new LlmGuardService(config, null, logService, ps);
        guard.init();
        guard.setSettings(true, true, true);

        llm = new LlmConfigService(config, rl, guard, ps);
        llm.init();
        llm.setLlmEnabled(true);
        llm.setLlmConfig("gpt", "http://127.0.0.1:" + llmServer.getAddress().getPort() + "/v1/chat/completions",
                "test-model", 8000, 2000);
        llm.setLlmApiKey("test-key");
    }

    private void applyPs(PsMode mode, boolean failOpen, String protectUrl) {
        PromptSecurityService.Settings s = new PromptSecurityService.Settings();
        s.enabled = true;
        ReflectionTestUtils.setField(ps, "mode", mode);   // properties 전용이라 설정 묶음에 없다
        s.protectUrl = protectUrl;
        s.fileUrl = fake.fileUrl();
        s.appId = "test-app-id-0001";
        s.failOpen = failOpen;
        s.connectTimeoutSeconds = 2;
        s.readTimeoutSeconds = 3;
        ps.apply(s);
    }

    @AfterEach
    void tearDown() {
        llmServer.stop(0);
        fake.close();
        ps.shutdown();
        RequestContextHolder.resetRequestAttributes();
        LlmGuardContext.clear();
    }

    private static List<Map<String, String>> chat(String text) {
        List<Map<String, String>> l = new ArrayList<>();
        Map<String, String> m = new LinkedHashMap<>();
        m.put("role", "user");
        m.put("content", text);
        l.add(m);
        return l;
    }

    /** 스트림 결과 모음. */
    private static final class Sink {
        final List<String> chunks = Collections.synchronizedList(new ArrayList<>());
        final AtomicReference<String> done = new AtomicReference<>();
        final AtomicReference<String> errorCode = new AtomicReference<>();
        final AtomicReference<Map<String, Object>> signal = new AtomicReference<>();
        void run(LlmConfigService llm, List<Map<String, String>> msgs, List<Map<String, Object>> atts) {
            java.util.function.BiConsumer<String, Long> d = (t, ms) -> {
                done.set(t);
                signal.set(LlmGuardContext.takeLastPromptSecurity());
            };
            if (atts == null) {
                llm.callLlmChatStream(msgs, "SP", chunks::add, d, (c, m) -> errorCode.set(c));
            } else {
                llm.callLlmChatStream(msgs, "SP", atts, chunks::add, d, (c, m) -> errorCode.set(c));
            }
        }
    }

    private static void waitUntil(java.util.function.BooleanSupplier cond) throws InterruptedException {
        long end = System.currentTimeMillis() + 3000;
        while (!cond.getAsBoolean() && System.currentTimeMillis() < end) Thread.sleep(20);
        assertTrue(cond.getAsBoolean(), "시간 안에 조건이 만족되지 않았다");
    }

    // ── 분석(원샷 JSON) ───────────────────────────────────────

    @Test
    @DisplayName("분석 — PS 가 가린 프롬프트가 LLM 으로 가고, 원문은 가지 않는다")
    void analysisPromptModified() {
        fake.protect = c -> c.isPrompt()
                ? FakePromptSecurity.modify(c, c.text.replace("SECRET-TOKEN-123", "[REDACTED]"))
                : FakePromptSecurity.log(c);
        Map<String, Object> r = llm.callLlmAnalysis("스택 SECRET-TOKEN-123 분석");
        assertEquals(true, r.get("success"), String.valueOf(r));
        assertEquals(1, llmBodies.size());
        assertTrue(llmBodies.get(0).contains("[REDACTED]"));
        assertFalse(llmBodies.get(0).contains("SECRET-TOKEN-123"));
        assertEquals(Boolean.TRUE, ((Map<?, ?>) r.get("promptSecurity")).get("promptModified"));
        assertEquals(1, fake.promptCalls().size());
        assertEquals(1, fake.responseCalls().size());
        assertEquals("system", fake.promptCalls().get(0).user);
    }

    @Test
    @DisplayName("분석 — 프롬프트 block 이면 LLM 을 부르지 않는다")
    void analysisPromptBlocked() {
        fake.protect = c -> c.isPrompt() ? FakePromptSecurity.block(c) : FakePromptSecurity.log(c);
        Map<String, Object> r = llm.callLlmAnalysis("막힐 프롬프트");
        assertEquals(false, r.get("success"));
        assertEquals(PromptSecurityService.CODE_BLOCKED, r.get("errorCode"));
        assertEquals(0, llmBodies.size(), "막힌 프롬프트가 업스트림으로 갔다");
    }

    @Test
    @DisplayName("분석 — 응답 JSON 을 검사해 가린 값으로 바꾸고, block 이면 결과를 내보내지 않는다")
    void analysisResponse() {
        fake.protect = c -> c.isPrompt() ? FakePromptSecurity.log(c)
                : FakePromptSecurity.modify(c, c.text.replace("abcde@corp.com", "[EMAIL]"));
        Map<String, Object> r = llm.callLlmAnalysis("분석해 주세요");
        assertEquals(true, r.get("success"), String.valueOf(r));
        Map<?, ?> data = (Map<?, ?>) r.get("data");
        assertEquals("담당 [EMAIL]", data.get("summary"));
        assertTrue(fake.responseCalls().get(0).text.contains("abcde@corp.com"), "PS 는 원문 응답을 본다");
        assertEquals(Boolean.TRUE, ((Map<?, ?>) r.get("promptSecurity")).get("responseModified"));
        assertNull(r.get("outputGuard"), "PS 활성 중 자체 출력 가림은 건너뛴다");

        fake.protect = c -> c.isPrompt() ? FakePromptSecurity.log(c) : FakePromptSecurity.block(c);
        Map<String, Object> b = llm.callLlmAnalysis("분석해 주세요");
        assertEquals(false, b.get("success"));
        assertEquals(PromptSecurityService.CODE_BLOCKED, b.get("errorCode"));
        assertNull(b.get("data"));
    }

    @Test
    @DisplayName("분석 — PS 에는 업스트림이 받는 길이로 자른 프롬프트를 보낸다")
    void analysisTruncatedBeforeCheck() {
        llm.setLlmConfig("gpt", llm.getLlmApiUrl(), "test-model", 100, 2000);   // 400자
        String prompt = "가".repeat(1000);
        llm.callLlmAnalysis(prompt);
        String seen = fake.promptCalls().get(0).text;
        assertTrue(seen.length() <= 400 + 20, "PS 가 본 길이: " + seen.length());
        assertTrue(seen.endsWith("...(truncated)"));
    }

    @Test
    @DisplayName("PROTECT + fail-closed — PS 장애면 LLM 을 부르지 않고 PROMPT_SECURITY_ERROR")
    void failClosed() {
        applyPs(PsMode.PROTECT, false, "http://127.0.0.1:1/api/protect");
        Map<String, Object> r = llm.callLlmChat(chat("질문"), "SP");
        assertEquals(PromptSecurityService.CODE_ERROR, r.get("errorCode"));
        assertEquals(0, llmBodies.size());

        applyPs(PsMode.PROTECT, true, "http://127.0.0.1:1/api/protect");
        Map<String, Object> open = llm.callLlmChat(chat("질문"), "SP");
        assertEquals(true, open.get("success"), "fail-open 이면 그대로 진행");
    }

    // ── 채팅(원샷) ───────────────────────────────────────────

    @Test
    @DisplayName("채팅 — 응답 modify 는 가린 문구, PS 활성이면 자체 가림이 원문을 건드리지 않는다")
    void chatResponse() {
        fake.protect = c -> c.isPrompt() ? FakePromptSecurity.log(c)
                : FakePromptSecurity.modify(c, "가린 응답");
        Map<String, Object> r = llm.callLlmChat(chat("질문"), "SP");
        assertEquals("가린 응답", r.get("text"));

        fake.protect = FakePromptSecurity::log;
        Map<String, Object> raw = llm.callLlmChat(chat("질문"), "SP");
        assertTrue(((String) raw.get("text")).contains("abcde@corp.com"), "PS 가 대신하므로 자체 가림은 건너뛴다");
        assertTrue(llmBodies.get(0).contains("개인정보 보호 지침"), "출력 금지 지시문은 그대로 붙는다");
    }

    // ── 스트림 ───────────────────────────────────────────────

    @Test
    @DisplayName("PROTECT 스트림 — 검사 전엔 조각을 하나도 내보내지 않고, 검사 결과 전문을 한 번에 보낸다")
    void protectStreamBuffers() {
        AtomicInteger chunksAtCheck = new AtomicInteger(-1);
        Sink sink = new Sink();
        fake.protect = c -> {
            if (c.isPrompt()) return FakePromptSecurity.log(c);
            chunksAtCheck.set(sink.chunks.size());
            return FakePromptSecurity.modify(c, c.text.replace("abcde@corp.com", "[EMAIL]"));
        };
        sink.run(llm, chat("질문"), null);
        assertEquals(0, chunksAtCheck.get(), "PS 검사 전에 원문 조각이 나갔다");
        assertEquals(1, sink.chunks.size());
        String expected = STREAM_TEXT.replace("abcde@corp.com", "[EMAIL]");
        assertEquals(expected, sink.chunks.get(0));
        assertEquals(expected, sink.done.get(), "onDone 전문 = 내보낸 조각의 합(저장본)");
        assertEquals(Boolean.TRUE, sink.signal.get().get("responseModified"));
        assertEquals(STREAM_TEXT, fake.responseCalls().get(0).text);
    }

    @Test
    @DisplayName("PROTECT 스트림 — 응답 block 이면 조각 없이 onError(PROMPT_SECURITY_BLOCKED)")
    void protectStreamBlocked() {
        fake.protect = c -> c.isPrompt() ? FakePromptSecurity.log(c) : FakePromptSecurity.block(c);
        Sink sink = new Sink();
        sink.run(llm, chat("질문"), null);
        assertTrue(sink.chunks.isEmpty());
        assertNull(sink.done.get());
        assertEquals(PromptSecurityService.CODE_BLOCKED, sink.errorCode.get());
    }

    @Test
    @DisplayName("DETECT 스트림 — 원문을 그대로 흘리고, 끝난 뒤 응답 검사는 비동기 기록만")
    void detectStreamPassesThrough() throws Exception {
        applyPs(PsMode.DETECT, true, fake.protectUrl());
        fake.protect = FakePromptSecurity::block;
        Sink sink = new Sink();
        sink.run(llm, chat("질문"), null);
        assertTrue(sink.chunks.size() > 1, "DETECT 는 버퍼링하지 않는다");
        assertEquals(STREAM_TEXT, String.join("", sink.chunks));
        assertEquals(STREAM_TEXT, sink.done.get());
        assertNull(sink.errorCode.get(), "DETECT 는 block 이어도 막지 않는다");
        waitUntil(() -> fake.responseCalls().size() == 1);
        assertEquals(STREAM_TEXT, fake.responseCalls().get(0).text);
        assertEquals(1, llmBodies.size());
    }

    @Test
    @DisplayName("채팅 1턴 — 컨트롤러가 검사한 문구는 게이트가 다시 보내지 않는다(PS 프롬프트 호출 정확히 1회)")
    void screenedOnce() {
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest("POST", "/api/llm/chat/stream")));
        fake.protect = c -> c.isPrompt() ? FakePromptSecurity.modify(c, "가린 질문") : FakePromptSecurity.log(c);
        PromptSecurityService.ChatScreen cs = ps.screenChatInput("u", chat("원래 질문"), null);
        assertTrue(cs.allowed);
        // 스트림 스레드 흉내 — 요청 속성 대신 스냅샷
        LlmGuardContext.Snapshot snap = LlmGuardContext.capture();
        RequestContextHolder.resetRequestAttributes();
        LlmGuardContext.bind(snap);
        Sink sink = new Sink();
        sink.run(llm, cs.messages, null);
        assertEquals(1, fake.promptCalls().size(), "같은 문구를 게이트가 다시 검사했다");
        assertTrue(llmBodies.get(0).contains("가린 질문"));
        assertFalse(llmBodies.get(0).contains("원래 질문"));
    }

    @Test
    @DisplayName("표지가 없으면(다른 경로) 게이트가 직접 검사한다")
    void gateChecksWithoutMarker() {
        Sink sink = new Sink();
        sink.run(llm, chat("직접 호출"), null);
        assertEquals(1, fake.promptCalls().size());
        assertEquals("직접 호출", fake.promptCalls().get(0).text);
    }

    @Test
    @DisplayName("첨부 오버로드 — 표지가 없으면 첨부 파일 + 접기 전 원문으로 1회씩 검사, 위임 분기에서 다시 보지 않는다")
    void attachmentOverload() {
        Map<String, Object> att = new LinkedHashMap<>();
        att.put("name", "app.log");
        att.put("mediaType", "text/plain");
        att.put("data", Base64.getEncoder().encodeToString("ERROR java.lang.OutOfMemoryError".getBytes(StandardCharsets.UTF_8)));
        Sink sink = new Sink();
        sink.run(llm, chat("로그 봐 주세요"), List.of(att));
        assertEquals(1, fake.uploads.size(), "첨부 파일 검사 1회");
        assertEquals(1, fake.promptCalls().size(), "프롬프트 검사 1회");
        assertEquals("로그 봐 주세요", fake.promptCalls().get(0).text, "접기 전 원문으로 검사한다");
        assertTrue(llmBodies.get(0).contains("OutOfMemoryError"), "텍스트 첨부는 본문에 접혀 LLM 으로 간다");
        assertNotNull(sink.done.get());

        fake.fileDefault = FakePromptSecurity.fileDone("block");
        Map<String, Object> att2 = new LinkedHashMap<>(att);
        att2.put("data", Base64.getEncoder().encodeToString("다른 내용".getBytes(StandardCharsets.UTF_8)));
        Sink blocked = new Sink();
        blocked.run(llm, chat("이것도"), List.of(att2));
        assertEquals(PromptSecurityService.CODE_BLOCKED, blocked.errorCode.get());
        assertEquals(1, llmBodies.size(), "막힌 첨부가 업스트림으로 갔다");
    }
}
