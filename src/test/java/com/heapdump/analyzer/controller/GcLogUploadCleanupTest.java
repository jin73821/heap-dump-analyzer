package com.heapdump.analyzer.controller;

import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.model.entity.GcLogAnalysisEntity;
import com.heapdump.analyzer.parser.gclog.GcLogFormat;
import com.heapdump.analyzer.service.GcLogAnalyzerService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.File;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * GC 로그 업로드가 등록까지 끝나지 않으면 파일을 남기지 않는다 (2026-12-19, 보안 조치 S3-002).
 *
 * <p>종전엔 {@code catch (IOException)} 만 있어 판별 중 {@code OutOfMemoryError}·런타임 예외가 나면 파일이 DB 등록 없이 남았고,
 * 같은 이름으로 다시 올리면 409 로 막혔다.
 */
class GcLogUploadCleanupTest {

    @TempDir Path dir;
    private GcLogAnalyzerService gc;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        gc = Mockito.mock(GcLogAnalyzerService.class);
        HeapDumpConfig config = Mockito.mock(HeapDumpConfig.class);
        Mockito.when(config.getGcLogMaxFileBytes()).thenReturn(1L << 30);
        Mockito.when(gc.validateGcLogFilename(anyString())).thenAnswer(inv -> inv.getArgument(0));
        Mockito.when(gc.dumpFilesDir()).thenReturn(dir.toFile());
        Mockito.when(gc.tmpDir()).thenReturn(dir.resolve("tmp").toFile());
        mvc = MockMvcBuilders.standaloneSetup(new GcLogApiController(gc, null, null, null, config)).build();
    }

    private MockMultipartFile upload() {
        return new MockMultipartFile("gcLogFile", "gc.log", "text/plain", "[0.003s][info][gc] Using G1\n".getBytes());
    }

    private File stored() { return dir.resolve("gc.log").toFile(); }

    @Test
    @DisplayName("판별 중 Error(OOM 등) — 파일을 지운다")
    void errorDuringSniffRemovesFile() throws Exception {
        Mockito.when(gc.sniffFormat(any())).thenThrow(new OutOfMemoryError("test"));
        assertThrows(Exception.class, () -> mvc.perform(multipart("/api/gc-log/upload").file(upload())));
        assertFalse(stored().exists(), "등록되지 않은 업로드 파일이 남으면 같은 이름 재업로드가 409 로 막힌다");
    }

    @Test
    @DisplayName("등록 중 런타임 예외 — 파일을 지운다")
    void runtimeErrorDuringRegisterRemovesFile() throws Exception {
        Mockito.when(gc.sniffFormat(any())).thenReturn(GcLogFormat.UNIFIED);
        Mockito.when(gc.registerUploaded(anyString(), anyLong(), any(), any(), any())).thenThrow(new IllegalStateException("db down"));
        // standalone MockMvc 는 처리되지 않은 예외를 밖으로 던진다 — 여기서는 파일이 남는지만 본다
        assertThrows(Exception.class, () -> mvc.perform(multipart("/api/gc-log/upload").file(upload())));
        assertFalse(stored().exists());
    }

    @Test
    @DisplayName("GC 로그가 아님 — 400, 파일 없음")
    void notGcLogRemovesFile() throws Exception {
        Mockito.when(gc.sniffFormat(any())).thenReturn(GcLogFormat.UNKNOWN);
        mvc.perform(multipart("/api/gc-log/upload").file(upload())).andExpect(status().isBadRequest());
        assertFalse(stored().exists());
    }

    @Test
    @DisplayName("정상 등록 — 파일을 남긴다")
    void successKeepsFile() throws Exception {
        Mockito.when(gc.sniffFormat(any())).thenReturn(GcLogFormat.UNIFIED);
        GcLogAnalysisEntity e = new GcLogAnalysisEntity();
        e.setFilename("gc.log");
        Mockito.when(gc.registerUploaded(anyString(), anyLong(), any(), any(), any())).thenReturn(e);
        mvc.perform(multipart("/api/gc-log/upload").file(upload())).andExpect(status().isOk());
        assertTrue(stored().isFile());
    }
}
