package com.heapdump.analyzer.controller;

import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.service.AiInsightManager;
import com.heapdump.analyzer.service.ChromaSearchService;
import com.heapdump.analyzer.service.EmbeddingService;
import com.heapdump.analyzer.service.HeapDumpAnalyzerService;
import com.heapdump.analyzer.service.LlmConfigService;
import com.heapdump.analyzer.service.LlmRateLimitService;
import com.heapdump.analyzer.service.RagConfigService;
import com.heapdump.analyzer.service.RagKnowledgeExportService;
import com.heapdump.analyzer.service.RagService;
import com.heapdump.analyzer.service.llmguard.LlmGuardService;
import com.heapdump.analyzer.service.llmguard.MaskResult;
import com.heapdump.analyzer.util.FilenameValidator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * S3-001 — 힙 AI 인사이트 API 로 다른 분석 종류의 인사이트 키(비교 화면 {@code __compare__:} 등)에 쓰지 못하고,
 * LLM 응답 JSON 이 서버 필드(latencyMs·model)를 덮어쓰지 못하며, 비교 위험도는 4개 값으로 맞춰진다.
 * 종전엔 USER 가 {@code /api/llm/insight/save} 로 비교 키에 {@code latencyMs:"<img onerror>"} 를 저장하면
 * 비교 화면이 열릴 때 그대로 실행됐다(docs/security/S3_INPUT_VALIDATION.md).
 */
class AiInsightKeyGuardTest {

    private static final String COMPARE_KEY = "__compare__:0123456789abcdef0123456789abcdef01234567";

    private HeapDumpAnalyzerService analyzerService;
    private LlmConfigService llmConfig;
    private AiInsightManager aiInsight;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        analyzerService = Mockito.mock(HeapDumpAnalyzerService.class);
        Mockito.when(analyzerService.buildOomPromptSection(anyString())).thenReturn("");
        llmConfig = Mockito.mock(LlmConfigService.class);
        aiInsight = Mockito.mock(AiInsightManager.class);
        LlmGuardService guard = Mockito.mock(LlmGuardService.class);
        Mockito.when(guard.maskInPlace(any())).thenReturn(new MaskResult());

        HeapAiApiController controller = new HeapAiApiController(
                analyzerService, llmConfig,
                Mockito.mock(LlmRateLimitService.class),
                Mockito.mock(RagConfigService.class),
                aiInsight,
                Mockito.mock(HeapDumpConfig.class),
                Mockito.mock(RagService.class),
                Mockito.mock(EmbeddingService.class),
                Mockito.mock(ChromaSearchService.class),
                Mockito.mock(RagKnowledgeExportService.class),
                guard, new com.heapdump.analyzer.service.promptsecurity.PromptSecurityService(new com.heapdump.analyzer.config.HeapDumpConfig(), null));
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @AfterEach
    void restoreExtensionPolicy() {
        FilenameValidator.setAllowAllExtensions(false);
    }

    private ResultActions postJson(String url, String json) throws Exception {
        return mvc.perform(post(url).contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private static String saveBody(String filename, String insightJson) {
        return "{\"filename\":" + jsonString(filename) + ",\"insightData\":" + insightJson + "}";
    }

    private static String jsonString(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') sb.append('\\').append(c);
            else if (c < 0x20 || c > 0x7e) sb.append(String.format("\\u%04x", (int) c));
            else sb.append(c);
        }
        return sb.append('"').toString();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> savedMap(String key) {
        ArgumentCaptor<Map<String, Object>> cap = ArgumentCaptor.forClass(Map.class);
        Mockito.verify(aiInsight).saveAiInsight(eq(key), cap.capture());
        return cap.getValue();
    }

    private static Map<String, Object> llmSuccess(Map<String, Object> data) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("success", true);
        r.put("model", "server-model");
        r.put("latencyMs", 1234L);
        r.put("data", data);
        return r;
    }

    @Test
    @DisplayName("수동 저장 — 중첩된 값까지 합쳐 상한을 넘으면 400, 저장하지 않는다(S8-002)")
    void manualSaveRejectsTooLong() throws Exception {
        String half = "a".repeat(LlmGuardService.MAX_INPUT_CHARS / 2 + 1);
        postJson("/api/llm/insight/save", saveBody("app.hprof",
                "{\"severity\":\"low\",\"summary\":\"" + half + "\",\"recommendations\":[\"" + half + "\"]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("INPUT_TOO_LONG"));
        Mockito.verify(aiInsight, Mockito.never()).saveAiInsight(anyString(), anyMap());
    }

    // ── 수동 저장 ──────────────────────────────────────────────

    @Test
    @DisplayName("수동 저장 — 비교 인사이트 키는 확장자 제한을 끈 상태에서도 400, 저장하지 않는다")
    void manualSaveRejectsCompareKeyEvenWhenAllExtensionsAllowed() throws Exception {
        FilenameValidator.setAllowAllExtensions(true);
        postJson("/api/llm/insight/save",
                saveBody(COMPARE_KEY, "{\"severity\":\"low\",\"latencyMs\":\"<img src=x onerror=alert(1)>\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());
        Mockito.verify(aiInsight, Mockito.never()).saveAiInsight(anyString(), anyMap());
    }

    @Test
    @DisplayName("수동 저장 — 다른 도메인 키·대소문자·전각·폭 없는 문자 변형도 거부한다")
    void manualSaveRejectsSyntheticKeyVariants() throws Exception {
        FilenameValidator.setAllowAllExtensions(true);
        String[] keys = {
                "__gclog__:gc.log", "__threaddump__:a.txt", "__core__:core.1", "__heapthreads__:a.hprof",
                "__COMPARE__:abc", "＿_compare__:abc", "_​_compare__:abc", "__compare__：abc",
                "__cómpare__:abc", " __compare__:abc"
        };
        for (String k : keys) {
            postJson("/api/llm/insight/save", saveBody(k, "{\"severity\":\"low\"}"))
                    .andExpect(status().isBadRequest());
        }
        Mockito.verify(aiInsight, Mockito.never()).saveAiInsight(anyString(), anyMap());
    }

    @Test
    @DisplayName("수동 저장 — 기본 확장자 정책에서도 비교 키는 거부된다")
    void manualSaveRejectsCompareKeyByDefault() throws Exception {
        postJson("/api/llm/insight/save", saveBody(COMPARE_KEY, "{\"severity\":\"low\"}"))
                .andExpect(status().isBadRequest());
        Mockito.verify(aiInsight, Mockito.never()).saveAiInsight(anyString(), anyMap());
    }

    @Test
    @DisplayName("수동 저장 — 힙 파일명은 저장되고, 숫자가 아닌 latencyMs 는 빠진다")
    void manualSaveStripsNonNumericLatency() throws Exception {
        postJson("/api/llm/insight/save",
                saveBody("app.hprof", "{\"severity\":\"High\",\"summary\":\"s\",\"latencyMs\":\"<svg onload=1>\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
        Map<String, Object> saved = savedMap("app.hprof");
        assertThat(saved).doesNotContainKey("latencyMs");
        assertThat(saved).containsEntry("summary", "s");
    }

    @Test
    @DisplayName("수동 저장 — 숫자 latencyMs 는 그대로 둔다(재시도 정상 경로)")
    void manualSaveKeepsNumericLatency() throws Exception {
        postJson("/api/llm/insight/save",
                saveBody("app.hprof", "{\"severity\":\"High\",\"latencyMs\":2500,\"model\":\"m\"}"))
                .andExpect(status().isOk());
        assertThat(savedMap("app.hprof").get("latencyMs")).isInstanceOf(Number.class);
    }

    // ── 힙 분석 ───────────────────────────────────────────────

    @Test
    @DisplayName("힙 분석 — 합성 키로 요청하면 LLM 을 부르기 전에 400")
    void heapAnalyzeRejectsSyntheticKeyBeforeLlmCall() throws Exception {
        FilenameValidator.setAllowAllExtensions(true);
        postJson("/api/llm/analyze", "{\"prompt\":\"== x ==\",\"filename\":" + jsonString(COMPARE_KEY) + "}")
                .andExpect(status().isBadRequest());
        Mockito.verify(llmConfig, Mockito.never()).callLlmAnalysis(anyString());
        Mockito.verify(aiInsight, Mockito.never()).saveAiInsight(anyString(), anyMap());
    }

    @Test
    @DisplayName("힙 분석 — LLM 응답 JSON 의 latencyMs·model 은 서버 값이 이긴다")
    void heapAnalyzeServerFieldsWinOverLlmJson() throws Exception {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("severity", "High");
        data.put("summary", "요약");
        data.put("latencyMs", "<img src=x onerror=alert(1)>");
        data.put("model", "<b>llm</b>");
        Mockito.when(llmConfig.callLlmAnalysis(anyString())).thenReturn(llmSuccess(data));

        postJson("/api/llm/analyze", "{\"prompt\":\"== x ==\",\"filename\":\"app.hprof\",\"save\":true}")
                .andExpect(status().isOk());
        Map<String, Object> saved = savedMap("app.hprof");
        assertThat(saved.get("latencyMs")).isEqualTo(1234L);
        assertThat(saved.get("model")).isEqualTo("server-model");
        assertThat(saved).containsEntry("summary", "요약");
    }

    // ── 비교 분석 ─────────────────────────────────────────────

    @Test
    @DisplayName("비교 분석 — 모르는 위험도는 지우고(원문은 severityRaw), latencyMs 는 서버 값으로 저장")
    void compareAnalyzeNormalizesSeverityAndLatency() throws Exception {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("severity", "<img src=x onerror=alert(1)>");
        data.put("latencyMs", "<svg onload=alert(2)>");
        data.put("summary", "요약");
        Mockito.when(llmConfig.callLlmAnalysis(anyString())).thenReturn(llmSuccess(data));

        postJson("/api/llm/compare/analyze",
                "{\"base\":\"a.hprof\",\"target\":\"b.hprof\",\"prompt\":\"== x ==\",\"save\":true}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.severity").doesNotExist());

        ArgumentCaptor<String> keyCap = ArgumentCaptor.forClass(String.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> mapCap = ArgumentCaptor.forClass(Map.class);
        Mockito.verify(aiInsight).saveAiInsight(keyCap.capture(), mapCap.capture());
        assertThat(keyCap.getValue()).startsWith("__compare__:");
        Map<String, Object> saved = mapCap.getValue();
        assertThat(saved).doesNotContainKey("severity");
        assertThat(saved.get("severityRaw")).isEqualTo("<img src=x onerror=alert(1)>");
        assertThat(saved.get("latencyMs")).isEqualTo(1234L);
        assertThat(saved.get("compareBase")).isEqualTo("a.hprof");
    }

    @Test
    @DisplayName("비교 위험도 — 대소문자·꼬리말이 붙어도 4개 값으로 맞춘다")
    void compareSeverityHeadMatch() {
        String[][] cases = {
                {"critical", "critical"}, {"HIGH", "high"}, {"High (근거: 증가율)", "high"},
                {"medium", "medium"}, {"Low/양호", "low"}, {" low ", "low"}
        };
        for (String[] c : cases) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("severity", c[0]);
            HeapAiApiController.normalizeCompareSeverity(m);
            assertThat(m.get("severity")).as(c[0]).isEqualTo(c[1]);
            assertThat(m).doesNotContainKey("severityRaw");
        }
        Map<String, Object> num = new LinkedHashMap<>();
        num.put("severity", 3);
        HeapAiApiController.normalizeCompareSeverity(num);
        assertThat(num).doesNotContainKey("severity");
    }

    @Test
    @DisplayName("합성 키 판정 — 평범한 힙 파일명은 통과한다(밑줄 시작만, 콜론만으로는 거부하지 않음)")
    void ordinaryHeapNamesAreNotSynthetic() {
        assertThat(HeapAiApiController.looksLikeSyntheticInsightKey("app.hprof")).isFalse();
        assertThat(HeapAiApiController.looksLikeSyntheticInsightKey("_heap_20261215.hprof")).isFalse();
        assertThat(HeapAiApiController.looksLikeSyntheticInsightKey("heap:01.hprof")).isFalse();
        assertThat(HeapAiApiController.looksLikeSyntheticInsightKey("__compare__:abc")).isTrue();
    }

    // ── 조회·삭제 (S3-005 잔여) ──────────────────────────────────

    @Test
    @DisplayName("S3-005 — 조회·삭제도 합성 키는 400, 다른 화면의 AI 결과를 읽거나 지우지 않는다")
    void loadAndDeleteRejectSyntheticKeys() throws Exception {
        FilenameValidator.setAllowAllExtensions(true);
        for (String key : new String[]{COMPARE_KEY, "__gclog__:gc.log", "__threaddump__:a.txt", "__core__:core.1",
                "__heapthreads__:a.hprof", "__COMPARE__:abc"}) {
            mvc.perform(get("/api/llm/insight/{f}", key)).andExpect(status().isBadRequest());
            mvc.perform(delete("/api/llm/insight/{f}", key)).andExpect(status().isBadRequest());
        }
        Mockito.verify(aiInsight, Mockito.never()).loadAiInsight(anyString());
        Mockito.verify(aiInsight, Mockito.never()).deleteAiInsight(anyString());
    }

    @Test
    @DisplayName("S3-005 — 평범한 힙 파일명은 그대로 조회·삭제된다")
    void loadAndDeleteHeapNameStillWork() throws Exception {
        Map<String, Object> saved = new LinkedHashMap<>();
        saved.put("severity", "low");
        Mockito.when(aiInsight.loadAiInsight("app.hprof")).thenReturn(saved);
        Mockito.when(aiInsight.deleteAiInsight("app.hprof")).thenReturn(true);
        mvc.perform(get("/api/llm/insight/{f}", "app.hprof"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.found").value(true))
                .andExpect(jsonPath("$.severity").value("low"));
        mvc.perform(delete("/api/llm/insight/{f}", "app.hprof"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
        Mockito.verify(aiInsight).deleteAiInsight("app.hprof");
    }

    // ── 화면 ──────────────────────────────────────────────────

    @Test
    @DisplayName("compare.html — 위험도 라벨은 escHtml, latency 는 숫자로 바꿔 출력한다")
    void compareTemplateEscapesLabelAndLatency() throws Exception {
        String html = Files.readString(Path.of("src/main/resources/templates/compare.html"));
        int start = html.indexOf("function cmpAiShowResult(");
        int end = html.indexOf("function cmpAiShowError(", start);
        assertThat(start).isPositive();
        String fn = html.substring(start, end);
        assertThat(fn).contains("escHtml(sm.label)");
        assertThat(fn).doesNotContain("+ sm.label +");
        assertThat(fn).doesNotContain("(result.latencyMs || d.latencyMs) + 'ms'");
        assertThat(fn).contains("Number(result.latencyMs || d.latencyMs)");
    }
}
