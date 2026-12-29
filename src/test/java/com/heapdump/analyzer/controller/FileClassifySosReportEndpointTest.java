package com.heapdump.analyzer.controller;

import com.heapdump.analyzer.model.entity.AnalysisHistoryEntity;
import com.heapdump.analyzer.service.CoreDumpAnalyzerService;
import com.heapdump.analyzer.service.GcLogAnalyzerService;
import com.heapdump.analyzer.service.HeapDumpAnalyzerService;
import com.heapdump.analyzer.service.SosReportAnalyzerService;
import com.heapdump.analyzer.service.ThreadDumpAnalyzerService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 파일 분류 → sosreport 저장소 이동(2026-12-23). 들어오는 방향만 있다 — 내용으로 확인된 파일이라 다른 유형으로 내보내지 않는다.
 * 실제 형식 확인·이동은 {@code SosReportAnalyzerServiceTest} 가 본다.
 */
class FileClassifySosReportEndpointTest {

    private static final String XZ = "sosreport-web01-2026-12-01-abc.tar.xz";

    @TempDir Path root;
    private File heapDir, gcDir, sosDir;
    private HeapDumpAnalyzerService heap;
    private GcLogAnalyzerService gc;
    private SosReportAnalyzerService sos;
    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception {
        heapDir = Files.createDirectories(root.resolve("heap")).toFile();
        File coreDir = Files.createDirectories(root.resolve("core")).toFile();
        gcDir = Files.createDirectories(root.resolve("gc")).toFile();
        File tdDir = Files.createDirectories(root.resolve("td")).toFile();
        sosDir = Files.createDirectories(root.resolve("sos")).toFile();
        heap = Mockito.mock(HeapDumpAnalyzerService.class);
        CoreDumpAnalyzerService core = Mockito.mock(CoreDumpAnalyzerService.class);
        gc = Mockito.mock(GcLogAnalyzerService.class);
        ThreadDumpAnalyzerService td = Mockito.mock(ThreadDumpAnalyzerService.class);
        sos = Mockito.mock(SosReportAnalyzerService.class);
        Mockito.when(heap.heapDumpFilesDirectory()).thenReturn(heapDir);
        Mockito.when(core.dumpFilesDir()).thenReturn(coreDir);
        Mockito.when(gc.fileOf(anyString())).thenAnswer(inv -> new File(gcDir, inv.getArgument(0)));
        Mockito.when(td.fileOf(anyString())).thenAnswer(inv -> new File(tdDir, inv.getArgument(0)));
        Mockito.when(sos.fileOf(anyString())).thenAnswer(inv -> new File(sosDir, inv.getArgument(0)));
        Mockito.when(heap.findHistoryEntity(anyString())).thenReturn(Optional.empty());
        Mockito.when(core.getEntity(anyString())).thenReturn(Optional.empty());
        HeapFileApiController c = new HeapFileApiController(heap, core, gc);
        c.threadDumpService = td;
        c.sosReportService = sos;
        mvc = MockMvcBuilders.standaloneSetup(c).build();
    }

    private void touch(File dir, String name) throws Exception { Files.writeString(new File(dir, name).toPath(), "x"); }

    private ResultActions classify(String fn, String type, String from) throws Exception {
        String body = "{\"fileType\":\"" + type + "\"" + (from == null ? "" : ",\"from\":\"" + from + "\"") + "}";
        return mvc.perform(post("/api/files/" + fn + "/classify").contentType(MediaType.APPLICATION_JSON).content(body));
    }

    @Test
    @DisplayName("힙 저장소의 기타 파일 → sosreport: 편입 → 힙 기록만 삭제 → 라벨 제거")
    void othersToSosReport() throws Exception {
        touch(heapDir, XZ);
        Mockito.when(heap.resolveServerNameByFilename(XZ)).thenReturn("web-01");
        classify(XZ, "sosreport", "others").andExpect(status().isOk())
                .andExpect(jsonPath("$.moved").value(true)).andExpect(jsonPath("$.fileType").value("sosreport"));
        InOrder order = Mockito.inOrder(sos, heap);
        order.verify(sos).adoptFile(eq(new File(heapDir, XZ)), anyString(), eq("web-01"));
        order.verify(heap).deleteHistoryRecordOnly(XZ);
        order.verify(heap).removeFileClassification(XZ);
        Mockito.verify(heap, Mockito.never()).saveFileClassification(anyString(), anyString());
    }

    @Test
    @DisplayName(".tar.gz 는 힙 목록에서 .gz 를 뗀 이름으로 온다 — 디스크의 실제 파일을 옮기고 기록은 목록 이름으로 지운다")
    void gzListedWithoutSuffix() throws Exception {
        touch(heapDir, "sosreport-a.tar.gz");
        classify("sosreport-a.tar", "sosreport", "others").andExpect(status().isOk()).andExpect(jsonPath("$.moved").value(true));
        Mockito.verify(sos).adoptFile(eq(new File(heapDir, "sosreport-a.tar.gz")), anyString(), any());
        Mockito.verify(heap).deleteHistoryRecordOnly("sosreport-a.tar");
    }

    @Test
    @DisplayName("sosreport 가 아니면 400, 이름 충돌이면 409 — 원 저장소의 기록은 그대로")
    void rejectedLeavesSourceAlone() throws Exception {
        touch(heapDir, "a.tar");
        Mockito.when(sos.adoptFile(any(), anyString(), any())).thenThrow(new IllegalArgumentException("sos report 가 만든 아카이브가 아닙니다."));
        classify("a.tar", "sosreport", "others").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("error")).andExpect(jsonPath("$.message").value(containsString("아카이브가 아닙니다")));

        touch(heapDir, XZ);
        touch(sosDir, XZ);
        Mockito.doThrow(new IllegalStateException("sosreport 저장소에 같은 이름의 파일이 이미 있습니다")).when(sos).adoptFile(any(), anyString(), any());
        classify(XZ, "sosreport", "others").andExpect(status().isConflict());
        Mockito.verify(heap, Mockito.never()).deleteHistoryRecordOnly(anyString());
    }

    @Test
    @DisplayName("sosreport 는 다른 유형으로 분류되지 않는다 — 라벨도 남기지 않는다 / 이미 sosreport 면 옮기지 않는다")
    void noWayOut() throws Exception {
        touch(sosDir, XZ);
        for (String t : new String[]{"others", "heapdump", "core", "exec", "gclog", "threaddump"}) {
            classify(XZ, t, "sosreport").andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value(containsString("다른 유형")));
        }
        Mockito.verify(heap, Mockito.never()).saveFileClassification(anyString(), anyString());
        classify(XZ, "sosreport", "sosreport").andExpect(status().isOk()).andExpect(jsonPath("$.moved").value(false));
        Mockito.verify(sos, Mockito.never()).adoptFile(any(), anyString(), any());
    }

    @Test
    @DisplayName("분석 결과가 있거나 분석 중인 파일은 옮기지 않는다 / 어디에도 없으면 404")
    void blockedAndMissing() throws Exception {
        touch(heapDir, "done.tar");
        AnalysisHistoryEntity h = new AnalysisHistoryEntity();
        h.setStatus("SUCCESS");
        Mockito.when(heap.findHistoryEntity("done.tar")).thenReturn(Optional.of(h));
        classify("done.tar", "sosreport", "others").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("sosreport로 분류할 수 없습니다")));
        touch(gcDir, "busy.tar");
        Mockito.when(gc.isAnalyzing("busy.tar")).thenReturn(true);
        classify("busy.tar", "sosreport", "gclog").andExpect(status().isConflict());
        classify("ghost.tar.xz", "sosreport", null).andExpect(status().isNotFound());
        Mockito.verify(sos, Mockito.never()).adoptFile(any(), anyString(), any());
    }
}
