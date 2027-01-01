package com.heapdump.analyzer.controller;

import org.springframework.test.util.ReflectionTestUtils;
import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.model.entity.AiChatMessage;
import com.heapdump.analyzer.model.entity.AiChatSession;
import com.heapdump.analyzer.repository.AiChatMessageRepository;
import com.heapdump.analyzer.repository.AiChatSessionRepository;
import com.heapdump.analyzer.repository.AnalysisHistoryRepository;
import com.heapdump.analyzer.service.AiInsightManager;
import com.heapdump.analyzer.service.ChromaSearchService;
import com.heapdump.analyzer.service.EmbeddingService;
import com.heapdump.analyzer.service.HeapDumpAnalyzerService;
import com.heapdump.analyzer.service.LlmConfigService;
import com.heapdump.analyzer.service.LlmRateLimitService;
import com.heapdump.analyzer.service.RagConfigService;
import com.heapdump.analyzer.service.RagKnowledgeExportService;
import com.heapdump.analyzer.service.RagService;
import com.heapdump.analyzer.service.llmguard.LlmGuardLogService;
import com.heapdump.analyzer.service.llmguard.LlmGuardService;
import com.heapdump.analyzer.service.promptsecurity.FakePromptSecurity;
import com.heapdump.analyzer.service.promptsecurity.PromptSecurityService;
import com.heapdump.analyzer.service.promptsecurity.PsMode;
import com.heapdump.analyzer.util.LlmGuardContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 채팅 경로의 사내 Prompt Security 검사 — <b>저장·RAG·LLM 호출보다 앞</b>(함정 125).
 * 거부면 아무것도 저장하지 않고, 가렸으면 가린 문구를 저장·전송하며 화면에 신호를 준다. 우회 저장 경로도 같은 판정.
 *
 * <p>독립 MockMvc 의 SSE 본문은 ISO-8859-1 이라 한글이 깨진다 — SSE 로 확인하는 값은 ASCII 로 쓴다.
 */
class AiChatPromptSecurityFlowTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private FakePromptSecurity fake;
    private PromptSecurityService ps;
    private AiChatSessionRepository sessionRepo;
    private AiChatMessageRepository messageRepo;
    private RagService ragService;
    private LlmConfigService llmConfig;
    private MockMvc chatMvc;
    private MockMvc apiMvc;
    private AiInsightManager aiInsight;
    private final UsernamePasswordAuthenticationToken alice = new UsernamePasswordAuthenticationToken(
            "alice", "x", List.of(new SimpleGrantedAuthority("ROLE_USER")));

    @BeforeEach
    void setUp() throws Exception {
        fake = new FakePromptSecurity();
        ps = new PromptSecurityService(new HeapDumpConfig(), Mockito.mock(LlmGuardLogService.class));
        PromptSecurityService.Settings s = new PromptSecurityService.Settings();
        s.enabled = true;
        ReflectionTestUtils.setField(ps, "mode", PsMode.PROTECT);   // properties 전용이라 설정 묶음에 없다
        s.protectUrl = fake.protectUrl();
        s.fileUrl = fake.fileUrl();
        s.appId = "test-app-id-0001";
        s.connectTimeoutSeconds = 2;
        s.readTimeoutSeconds = 3;
        ps.apply(s);

        sessionRepo = Mockito.mock(AiChatSessionRepository.class);
        messageRepo = Mockito.mock(AiChatMessageRepository.class);
        ragService = Mockito.mock(RagService.class);
        llmConfig = Mockito.mock(LlmConfigService.class);
        HeapDumpConfig config = Mockito.mock(HeapDumpConfig.class);
        Mockito.when(config.getSseEmitterTimeoutMinutes()).thenReturn(1);
        Mockito.when(ragService.fetchContextForLlm(anyString())).thenReturn("");
        Mockito.when(messageRepo.save(any(AiChatMessage.class))).thenAnswer(inv -> inv.getArgument(0));
        Mockito.when(llmConfig.getLlmChatSystemPrompt()).thenReturn("SP");
        AiChatSession session = new AiChatSession();
        session.setId(7L);
        session.setUsername("alice");
        session.setTitle("새 채팅");
        session.setMessageCount(0);
        Mockito.when(sessionRepo.findById(7L)).thenReturn(Optional.of(session));

        LlmGuardService guard = new LlmGuardService(null, null, null, ps);
        guard.init();
        guard.setSettings(true, true, true);

        AiChatController chat = new AiChatController(sessionRepo, messageRepo,
                Mockito.mock(AnalysisHistoryRepository.class), Mockito.mock(HeapDumpAnalyzerService.class),
                llmConfig, config, ragService, guard, ps);
        chatMvc = MockMvcBuilders.standaloneSetup(chat).build();

        HeapDumpAnalyzerService analyzer = Mockito.mock(HeapDumpAnalyzerService.class);
        Mockito.when(analyzer.buildOomPromptSection(anyString())).thenReturn("");
        aiInsight = Mockito.mock(AiInsightManager.class);
        HeapAiApiController api = new HeapAiApiController(analyzer, llmConfig,
                Mockito.mock(LlmRateLimitService.class), Mockito.mock(RagConfigService.class), aiInsight, config,
                ragService, Mockito.mock(EmbeddingService.class), Mockito.mock(ChromaSearchService.class),
                Mockito.mock(RagKnowledgeExportService.class), guard, ps);
        apiMvc = MockMvcBuilders.standaloneSetup(api).build();
    }

    @AfterEach
    void tearDown() {
        ps.shutdown();
        fake.close();
        LlmGuardContext.clear();
    }

    private static String body(String text) throws Exception {
        Map<String, Object> b = new LinkedHashMap<>();
        List<Map<String, String>> msgs = new ArrayList<>();
        msgs.add(Map.of("role", "user", "content", text));
        b.put("messages", msgs);
        return JSON.writeValueAsString(b);
    }

    private String stream(String url, String json) throws Exception {
        MvcResult r = chatOrApi(url).perform(post(url).principal(alice)
                .contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(request().asyncStarted()).andReturn();
        chatOrApi(url).perform(asyncDispatch(r));
        return r.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private MockMvc chatOrApi(String url) { return url.startsWith("/api/ai-chat") ? chatMvc : apiMvc; }

    private static JsonNode event(String sse, String name) {
        Matcher m = Pattern.compile("event:" + name + "\\s*\\ndata:(\\{.*})").matcher(sse);
        assertTrue(m.find(), name + " 이벤트가 없다: " + sse);
        return JSON.readTree(m.group(1));
    }

    /** LLM 스트림 흉내 — 받은 messages 를 돌려주고 "ok" 한 조각 후 done. */
    @SuppressWarnings("unchecked")
    private ArgumentCaptor<List<Map<String, String>>> answerStream(boolean withAttachments) {
        ArgumentCaptor<List<Map<String, String>>> cap = ArgumentCaptor.forClass(List.class);
        org.mockito.stubbing.Answer<Void> a = inv -> {
            int n = inv.getArguments().length;
            java.util.function.Consumer<String> onChunk = inv.getArgument(n - 3);
            java.util.function.BiConsumer<String, Long> onDone = inv.getArgument(n - 2);
            onChunk.accept("ok");
            onDone.accept("ok", 5L);
            return null;
        };
        if (withAttachments) {
            Mockito.doAnswer(a).when(llmConfig).callLlmChatStream(cap.capture(), anyString(), anyList(), any(), any(), any());
        } else {
            Mockito.doAnswer(a).when(llmConfig).callLlmChatStream(cap.capture(), anyString(), any(), any(), any());
        }
        return cap;
    }

    @Test
    @DisplayName("AI Chat 스트림 — 프롬프트 block 이면 error 이벤트만, 저장·RAG·LLM 호출 없음")
    void streamBlocked() throws Exception {
        fake.protect = FakePromptSecurity::block;
        JsonNode e = event(stream("/api/ai-chat/sessions/7/stream", body("phone 010-0000-0000")), "error");
        assertEquals(PromptSecurityService.CODE_BLOCKED, e.get("errorCode").asText());
        Mockito.verify(messageRepo, Mockito.never()).save(any());
        Mockito.verify(ragService, Mockito.never()).fetchContextForLlm(anyString());
        Mockito.verify(llmConfig, Mockito.never()).callLlmChatStream(anyList(), any(), anyList(), any(), any(), any());
    }

    @Test
    @DisplayName("AI Chat 스트림 — modify 면 가린 문구를 저장·RAG·LLM 에 쓰고 done 에 promptSecurity 신호")
    void streamModified() throws Exception {
        fake.protect = c -> FakePromptSecurity.modify(c, "passport [REDACTED_1]");
        ArgumentCaptor<List<Map<String, String>>> sent = answerStream(true);
        String sse = stream("/api/ai-chat/sessions/7/stream", body("passport M12345678"));
        JsonNode done = event(sse, "done");
        assertTrue(done.get("promptSecurity").get("promptModified").asBoolean());
        assertEquals("passport [REDACTED_1]", done.get("promptSecurity").get("prompt").asText());

        ArgumentCaptor<AiChatMessage> saved = ArgumentCaptor.forClass(AiChatMessage.class);
        Mockito.verify(messageRepo, Mockito.atLeastOnce()).save(saved.capture());
        assertEquals("passport [REDACTED_1]", saved.getAllValues().get(0).getContent(), "원문이 저장됐다");
        Mockito.verify(ragService).fetchContextForLlm("passport [REDACTED_1]");
        assertEquals("passport [REDACTED_1]", sent.getValue().get(0).get("content"));
        assertEquals(1, fake.promptCalls().size());
    }

    @Test
    @DisplayName("우회 저장 — user 는 프롬프트, assistant 는 응답으로 검사(block 400 / modify 는 가린 값 저장)")
    void saveMessage() throws Exception {
        fake.protect = FakePromptSecurity::block;
        chatMvc.perform(post("/api/ai-chat/sessions/7/messages").principal(alice)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"role\":\"user\",\"content\":\"x\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value(PromptSecurityService.CODE_BLOCKED));
        Mockito.verify(messageRepo, Mockito.never()).save(any());

        fake.protect = c -> FakePromptSecurity.modify(c, "masked answer");
        chatMvc.perform(post("/api/ai-chat/sessions/7/messages").principal(alice)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"role\":\"assistant\",\"content\":\"raw answer\"}"))
                .andExpect(status().isOk());
        ArgumentCaptor<AiChatMessage> saved = ArgumentCaptor.forClass(AiChatMessage.class);
        Mockito.verify(messageRepo).save(saved.capture());
        assertEquals("masked answer", saved.getValue().getContent());
        assertEquals("response", fake.calls.get(1).field);
    }

    @Test
    @DisplayName("분석 화면 채팅(JSON) — block 은 200 + PROMPT_SECURITY_BLOCKED, LLM 호출 없음")
    void apiChatBlocked() throws Exception {
        fake.protect = FakePromptSecurity::block;
        apiMvc.perform(post("/api/llm/chat").principal(alice)
                        .contentType(MediaType.APPLICATION_JSON).content(body("x")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value(PromptSecurityService.CODE_BLOCKED));
        Mockito.verify(llmConfig, Mockito.never()).callLlmChat(anyList(), any());
    }

    @Test
    @DisplayName("분석 화면 채팅(JSON) — modify 면 가린 문구로 호출하고 결과에 promptSecurity 신호")
    @SuppressWarnings("unchecked")
    void apiChatModified() throws Exception {
        fake.protect = c -> FakePromptSecurity.modify(c, "masked q");
        ArgumentCaptor<List<Map<String, String>>> sent = ArgumentCaptor.forClass(List.class);
        Map<String, Object> ok = new LinkedHashMap<>();
        ok.put("success", true);
        ok.put("text", "a");
        Mockito.when(llmConfig.callLlmChat(sent.capture(), any())).thenReturn(ok);
        apiMvc.perform(post("/api/llm/chat").principal(alice)
                        .contentType(MediaType.APPLICATION_JSON).content(body("raw q")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.promptSecurity.promptModified").value(true))
                .andExpect(jsonPath("$.promptSecurity.prompt").value("masked q"));
        assertEquals("masked q", sent.getValue().get(0).get("content"));
    }

    @Test
    @DisplayName("분석 화면 스트림 — modify 면 가린 messages 로 호출하고 done 에 신호")
    void apiStreamModified() throws Exception {
        fake.protect = c -> FakePromptSecurity.modify(c, "masked s");
        ArgumentCaptor<List<Map<String, String>>> sent = answerStream(false);
        JsonNode done = event(stream("/api/llm/chat/stream", body("raw s")), "done");
        assertEquals("masked s", done.get("promptSecurity").get("prompt").asText());
        assertEquals("masked s", sent.getValue().get(0).get("content"));
    }

    @Test
    @DisplayName("인사이트 수동 저장(우회 경로, 함정 89) — PS 응답 검사 block 이면 저장하지 않는다")
    void insightSaveBlocked() throws Exception {
        fake.protect = FakePromptSecurity::block;
        apiMvc.perform(post("/api/llm/insight/save").principal(alice).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"filename\":\"a.hprof\",\"insightData\":{\"summary\":\"s\",\"severity\":\"High\"}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value(PromptSecurityService.CODE_BLOCKED));
        Mockito.verify(aiInsight, Mockito.never()).saveAiInsight(anyString(), any());
    }

    private static String withHistory(String earlier) {
        return JSON.writeValueAsString(Map.of("messages", List.of(Map.of("role", "user", "content", earlier),
                Map.of("role", "assistant", "content", "a"), Map.of("role", "user", "content", "q"))));
    }

    @SuppressWarnings("unchecked")
    private ArgumentCaptor<List<Map<String, String>>> answerJson() {
        ArgumentCaptor<List<Map<String, String>>> sent = ArgumentCaptor.forClass(List.class);
        Mockito.when(llmConfig.callLlmChat(sent.capture(), any())).thenReturn(new LinkedHashMap<>(Map.of("success", true, "text", "a")));
        return sent;
    }

    @Test
    @DisplayName("세션 없는 채팅 — 앞선 이력도 PS 가 검사한다: 차단이면 거부, 가림이면 이력을 버린다(S8-006)")
    void clientHistoryScreened() throws Exception {
        ArgumentCaptor<List<Map<String, String>>> sent = answerJson();
        fake.protect = c -> c.text.contains("SECRET") ? FakePromptSecurity.block(c) : FakePromptSecurity.log(c);
        apiMvc.perform(post("/api/llm/chat").principal(alice).contentType(MediaType.APPLICATION_JSON).content(withHistory("SECRET")))
                .andExpect(jsonPath("$.errorCode").value(PromptSecurityService.CODE_BLOCKED));
        Mockito.verify(llmConfig, Mockito.never()).callLlmChat(anyList(), any());

        fake.protect = c -> c.text.contains("SECRET") ? FakePromptSecurity.modify(c, "x") : FakePromptSecurity.log(c);
        apiMvc.perform(post("/api/llm/chat").principal(alice).contentType(MediaType.APPLICATION_JSON).content(withHistory("SECRET")))
                .andExpect(jsonPath("$.success").value(true));
        assertEquals(1, sent.getValue().size());
        assertEquals("q", sent.getValue().get(0).get("content"));
    }

    @Test
    @DisplayName("세션 없는 채팅 — PS 가 없으면 앞선 이력의 민감정보를 가려서 보내고, system 역할은 400(S8-006)")
    void clientHistoryMasked() throws Exception {
        LlmGuardService guard = new LlmGuardService(null, null, null);
        guard.init();
        guard.setSettings(true, true, true);
        HeapDumpAnalyzerService analyzer = Mockito.mock(HeapDumpAnalyzerService.class);
        Mockito.when(analyzer.buildOomPromptSection(anyString())).thenReturn("");
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new HeapAiApiController(analyzer, llmConfig,
                Mockito.mock(LlmRateLimitService.class), Mockito.mock(RagConfigService.class), aiInsight, new HeapDumpConfig(),
                ragService, Mockito.mock(EmbeddingService.class), Mockito.mock(ChromaSearchService.class),
                Mockito.mock(RagKnowledgeExportService.class), guard, new PromptSecurityService(new HeapDumpConfig(), null))).build();
        ArgumentCaptor<List<Map<String, String>>> sent = answerJson();
        mvc.perform(post("/api/llm/chat").principal(alice).contentType(MediaType.APPLICATION_JSON).content(withHistory("주민 900101-1234567 번호")))
                .andExpect(jsonPath("$.success").value(true));
        assertEquals(3, sent.getValue().size());
        assertFalse(sent.getValue().get(0).get("content").contains("1234567"), sent.getValue().get(0).get("content"));

        mvc.perform(post("/api/llm/chat").principal(alice).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"messages\":[{\"role\":\"system\",\"content\":\"x\"},{\"role\":\"user\",\"content\":\"q\"}]}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("INVALID_MESSAGES"));
    }
}
