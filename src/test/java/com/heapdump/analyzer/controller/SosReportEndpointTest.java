package com.heapdump.analyzer.controller;

import com.heapdump.analyzer.model.entity.SosReportAnalysisEntity;
import com.heapdump.analyzer.parser.sosreport.SosException;
import com.heapdump.analyzer.service.SosReportAnalyzerService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Principal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** sosreport API — 오류 응답 계약({success,code,error})·상태 코드·수행자 전달. 서비스는 흉내 낸다. */
class SosReportEndpointTest {

    @TempDir Path dir;
    private SosReportAnalyzerService service;
    private MockMvc mvc;
    private static final Principal KIM = () -> "kim";
    private static final String NAME = "sosreport-web01.tar.xz";

    @BeforeEach
    void setUp() {
        service = Mockito.mock(SosReportAnalyzerService.class);
        Mockito.when(service.validateFilename(anyString())).thenAnswer(inv -> {
            String n = inv.getArgument(0);
            if (n.contains("..")) throw new IllegalArgumentException("Invalid filename: path traversal detected");
            return n;
        });
        Mockito.when(service.fileOf(anyString())).thenAnswer(inv -> new File(dir.toFile(), inv.getArgument(0)));
        mvc = MockMvcBuilders.standaloneSetup(new SosReportApiController(service)).build();
    }

    private static SosReportAnalysisEntity entity(String status) {
        SosReportAnalysisEntity e = new SosReportAnalysisEntity();
        e.setFilename(NAME);
        e.setFileSize(10L);
        e.setStatus(status);
        return e;
    }

    @Test
    @DisplayName("업로드 — 성공은 파일명, 거부는 서비스가 정한 상태 코드와 code 를 그대로 싣는다")
    void upload() throws Exception {
        Mockito.when(service.storeUpload(eq(NAME), anyLong(), any(), eq("kim"))).thenReturn(entity("NOT_ANALYZED"));
        mvc.perform(multipart("/api/sosreport/upload").file(new MockMultipartFile("sosReportFile", NAME, "application/x-xz", new byte[]{1, 2, 3})).principal(KIM))
                .andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true)).andExpect(jsonPath("$.filename").value(NAME));

        Mockito.when(service.storeUpload(eq("x.tar.xz"), anyLong(), any(), anyString()))
                .thenThrow(new SosReportAnalyzerService.UploadRejectedException("NOT_SOSREPORT", 400, "sosreport 아카이브가 아닙니다."));
        mvc.perform(multipart("/api/sosreport/upload").file(new MockMultipartFile("sosReportFile", "x.tar.xz", null, new byte[]{1})).principal(KIM))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.success").value(false)).andExpect(jsonPath("$.code").value("NOT_SOSREPORT"));

        Mockito.when(service.storeUpload(eq("dup.tar.xz"), anyLong(), any(), anyString()))
                .thenThrow(new SosReportAnalyzerService.UploadRejectedException("DUPLICATE_NAME", 409, "같은 이름"));
        mvc.perform(multipart("/api/sosreport/upload").file(new MockMultipartFile("sosReportFile", "dup.tar.xz", null, new byte[]{1})).principal(KIM))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DUPLICATE_NAME"));

        mvc.perform(multipart("/api/sosreport/upload").file(new MockMultipartFile("sosReportFile", NAME, null, new byte[0])).principal(KIM))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("EMPTY"));

        Mockito.when(service.storeUpload(eq("io.tar.xz"), anyLong(), any(), anyString())).thenThrow(new IOException("No space left on device"));
        mvc.perform(multipart("/api/sosreport/upload").file(new MockMultipartFile("sosReportFile", "io.tar.xz", null, new byte[]{1})).principal(KIM))
                .andExpect(status().isInternalServerError()).andExpect(jsonPath("$.code").value("IO_ERROR"));
    }

    @Test
    @DisplayName("분석 — 파일이 없으면 404, 이미 끝났으면 다시 걸지 않고, 재분석은 진행 중이면 409. 수행자를 넘긴다")
    void analyze() throws Exception {
        mvc.perform(post("/api/sosreport/analyze/" + NAME).principal(KIM)).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));

        Files.write(dir.resolve(NAME), new byte[]{1});
        Mockito.when(service.find(NAME)).thenReturn(Optional.of(entity("SUCCESS")));
        mvc.perform(post("/api/sosreport/analyze/" + NAME).principal(KIM)).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUCCESS"));
        Mockito.verify(service, Mockito.never()).submitAnalysis(anyString(), anyString());

        Mockito.when(service.find(NAME)).thenReturn(Optional.of(entity("NOT_ANALYZED")));
        mvc.perform(post("/api/sosreport/analyze/" + NAME).principal(KIM)).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ANALYZING"));
        Mockito.verify(service).submitAnalysis(NAME, "kim");

        Mockito.when(service.isAnalyzing(NAME)).thenReturn(true);
        mvc.perform(post("/api/sosreport/reanalyze/" + NAME).principal(KIM)).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ANALYZING"));
        Mockito.when(service.isAnalyzing(NAME)).thenReturn(false);
        mvc.perform(post("/api/sosreport/reanalyze/" + NAME).principal(KIM)).andExpect(status().isOk());
        Mockito.verify(service, Mockito.times(2)).submitAnalysis(NAME, "kim");
    }

    @Test
    @DisplayName("결과·색인 — 저장된 JSON 을 그대로, 없으면 404 NO_RESULT")
    void resultAndEntries() throws Exception {
        Mockito.when(service.loadResultJson(NAME)).thenReturn(Optional.of("{\"schema\":1}"));
        Mockito.when(service.loadIndexJson(NAME)).thenReturn(Optional.empty());
        mvc.perform(get("/api/sosreport/" + NAME + "/result")).andExpect(status().isOk()).andExpect(content().json("{\"schema\":1}"));
        mvc.perform(get("/api/sosreport/" + NAME + "/entries")).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NO_RESULT"));
    }

    @Test
    @DisplayName("원문 — 색인에 없는 경로는 400, 원본·결과 없음은 404, 바쁘면 409. 내부 예외 문구는 내보내지 않는다")
    void fileErrors() throws Exception {
        Map<String, Object> ok = new LinkedHashMap<>();
        ok.put("path", "var/log/messages"); ok.put("size", 5L); ok.put("offset", 0L); ok.put("text", "hello"); ok.put("next", -1L);
        Mockito.when(service.readFile(NAME, "var/log/messages", 0)).thenReturn(ok);
        mvc.perform(get("/api/sosreport/" + NAME + "/file").param("path", "var/log/messages").principal(KIM))
                .andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true)).andExpect(jsonPath("$.text").value("hello"));

        Mockito.when(service.readFile(NAME, "../../etc/passwd", 0)).thenThrow(new IllegalArgumentException("이 sosreport 에 없는 파일입니다."));
        mvc.perform(get("/api/sosreport/" + NAME + "/file").param("path", "../../etc/passwd").principal(KIM))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("BAD_REQUEST"));

        Mockito.when(service.readFile(NAME, "a", 0)).thenThrow(new SosException("FILE_MISSING", "원본 파일이 없습니다"));
        mvc.perform(get("/api/sosreport/" + NAME + "/file").param("path", "a").principal(KIM))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("FILE_MISSING"));

        Mockito.when(service.readFile(NAME, "b", 0)).thenThrow(new SosReportAnalyzerService.BusyException("다른 원문 요청을 처리하고 있습니다."));
        mvc.perform(get("/api/sosreport/" + NAME + "/file").param("path", "b").principal(KIM))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("BUSY"));

        Mockito.when(service.readFile(NAME, "c", 0)).thenThrow(new IllegalStateException("secret internal detail /opt/genspark/webapp_dump/data/sosreports/x"));
        mvc.perform(get("/api/sosreport/" + NAME + "/file").param("path", "c").principal(KIM))
                .andExpect(status().isInternalServerError()).andExpect(jsonPath("$.code").value("INTERNAL"))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("secret internal detail"))));

        mvc.perform(get("/api/sosreport/a..b/file").param("path", "x").principal(KIM)).andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("찾기 — 결과를 그대로 싣고, 이미 도는 찾기가 있으면 409")
    void search() throws Exception {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("query", "oom"); res.put("scope", "logs"); res.put("hits", new ArrayList<>()); res.put("files", 3);
        res.put("truncated", false); res.put("timedOut", false); res.put("elapsedMs", 12L);
        Mockito.when(service.search(NAME, "oom", "logs")).thenReturn(res);
        mvc.perform(get("/api/sosreport/" + NAME + "/search").param("q", "oom").principal(KIM))
                .andExpect(status().isOk()).andExpect(jsonPath("$.files").value(3)).andExpect(jsonPath("$.success").value(true));
        Mockito.when(service.search(NAME, "busy", "all")).thenThrow(new SosReportAnalyzerService.BusyException("다른 찾기가 진행 중입니다."));
        mvc.perform(get("/api/sosreport/" + NAME + "/search").param("q", "busy").param("scope", "all").principal(KIM))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("BUSY"));
    }

    @Test
    @DisplayName("다운로드·삭제 — 헤더 파일명은 HttpHeaderValues 로, 삭제는 수행자와 함께")
    void downloadAndDelete() throws Exception {
        mvc.perform(get("/api/sosreport/download/" + NAME).principal(KIM)).andExpect(status().isNotFound());
        Files.write(dir.resolve(NAME), new byte[]{1, 2, 3});
        mvc.perform(get("/api/sosreport/download/" + NAME).principal(KIM)).andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", containsString("attachment")))
                .andExpect(header().string("Content-Disposition", containsString(NAME)))
                .andExpect(header().longValue("Content-Length", 3));
        mvc.perform(delete("/api/sosreport/" + NAME).param("deleteFile", "false").principal(KIM)).andExpect(status().isOk());
        Mockito.verify(service).delete(NAME, false, "kim");
    }

    @Test
    @DisplayName("AI — 꺼져 있으면 부르지 않고, 성공하면 LLM 응답을 먼저 저장한 뒤 model·latencyMs 를 얹는다")
    void ai() throws Exception {
        Mockito.when(service.isLlmEnabled()).thenReturn(false);
        mvc.perform(post("/api/sosreport/" + NAME + "/ai-analyze").principal(KIM)).andExpect(jsonPath("$.errorCode").value("LLM_DISABLED"));
        Mockito.verify(service, Mockito.never()).analyzeWithAi(anyString());

        Mockito.when(service.isLlmEnabled()).thenReturn(true);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("severity", "High");
        data.put("summary", "요약");
        data.put("model", "llm-said-this");   // LLM 이 본문에 같은 키를 써도 서버 값이 이긴다
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("success", true); res.put("data", data); res.put("model", "real-model"); res.put("latencyMs", 1234L);
        Mockito.when(service.analyzeWithAi(NAME)).thenReturn(res);
        mvc.perform(post("/api/sosreport/" + NAME + "/ai-analyze").principal(KIM)).andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true)).andExpect(jsonPath("$.saved").value(true));
        @SuppressWarnings("unchecked") org.mockito.ArgumentCaptor<Map<String, Object>> stored = org.mockito.ArgumentCaptor.forClass(Map.class);
        Mockito.verify(service).saveAiInsight(eq(SosReportAnalyzerService.insightKey(NAME)), stored.capture());
        assertEq("real-model", stored.getValue().get("model"));
        assertEq("요약", stored.getValue().get("summary"));

        Mockito.when(service.loadAiInsight(anyString())).thenReturn(null);
        mvc.perform(get("/api/sosreport/" + NAME + "/ai-insight")).andExpect(jsonPath("$.found").value(false));
    }

    private static void assertEq(Object a, Object b) { org.junit.jupiter.api.Assertions.assertEquals(a, b); }
}
