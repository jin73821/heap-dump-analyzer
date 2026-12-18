package com.heapdump.analyzer.controller;

import tools.jackson.databind.ObjectMapper;
import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.repository.CoreDumpAnalysisRepository;
import com.heapdump.analyzer.service.AiInsightManager;
import com.heapdump.analyzer.service.CoreDumpAnalyzerService;
import com.heapdump.analyzer.service.CoreDumpSysrootService;
import com.heapdump.analyzer.service.HeapDumpAnalyzerService;
import com.heapdump.analyzer.service.LlmConfigService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 보안 조치 S3-009 (2026-12-18) — 코어·실행 파일 업로드가 남의 파일을 덮어쓰지 않고, 남의 코어를 실행 파일로 연결하지 못하며,
 * 없는 코어 이름으로 라이브러리 번들을 쌓지 못한다.
 *
 * <p>실제 {@link CoreDumpAnalyzerService}(임시 디렉토리) + 실제 컨트롤러를 MockMvc 로 돌린다. 페어링 저장소만 메모리 맵이다.
 */
class CoreDumpUploadOverwriteGuardTest {

    @TempDir
    Path tmp;

    private CoreDumpAnalyzerService core;
    private File dumpDir;
    private MockMvc mvc;
    private final Map<String, String> pairings = new HashMap<>();

    @BeforeEach
    void setUp() throws Exception {
        HeapDumpConfig config = Mockito.mock(HeapDumpConfig.class);
        Mockito.when(config.getCoreDumpDirectory()).thenReturn(tmp.toFile().getAbsolutePath());
        HeapDumpAnalyzerService heapFacade = Mockito.mock(HeapDumpAnalyzerService.class);
        Mockito.when(heapFacade.loadCoreExecPairings()).thenAnswer(inv -> new HashMap<>(pairings));
        Mockito.doAnswer(inv -> { pairings.put(inv.getArgument(0), inv.getArgument(1)); return null; })
                .when(heapFacade).saveCoreExecPairing(anyString(), anyString());
        core = new CoreDumpAnalyzerService(config, Mockito.mock(CoreDumpAnalysisRepository.class), new ObjectMapper(),
                heapFacade, Mockito.mock(LlmConfigService.class), Mockito.mock(AiInsightManager.class),
                Mockito.mock(CoreDumpSysrootService.class));
        dumpDir = core.dumpFilesDir();
        assertTrue(dumpDir.mkdirs());
        mvc = MockMvcBuilders.standaloneSetup(new CoreDumpApiController(core, null, null, config)).build();
    }

    private void put(String name, String content) throws Exception {
        Files.writeString(new File(dumpDir, name).toPath(), content, StandardCharsets.UTF_8);
    }

    private String read(String name) throws Exception {
        return Files.readString(new File(dumpDir, name).toPath(), StandardCharsets.UTF_8);
    }

    private static MockMultipartFile mf(String field, String name, String content) {
        return new MockMultipartFile(field, name, "application/octet-stream", content.getBytes(StandardCharsets.UTF_8));
    }

    private void assertNoUploadTemps() {
        File[] left = core.tmpDir().listFiles((d, n) -> n.startsWith("upload-"));
        assertTrue(left == null || left.length == 0, "업로드 임시 파일이 남으면 안 된다");
    }

    @Test
    @DisplayName("같은 이름의 코어는 409 — 기존 파일 내용이 그대로다")
    void duplicateCoreRejected() throws Exception {
        put("core.app.100", "OLD");
        mvc.perform(multipart("/api/core-dump/upload").file(mf("coreFile", "core.app.100", "NEW")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DUPLICATE_NAME"));
        assertEquals("OLD", read("core.app.100"));
        assertNoUploadTemps();
    }

    @Test
    @DisplayName("실행 파일 이름으로 남의 코어를 덮어쓰지 못한다 — 내용이 같아도 연결하지 않고, 이쪽 코어도 저장하지 않는다")
    void execNamedAsOtherCoreRejected() throws Exception {
        put("core.victim.1", "VICTIM");
        mvc.perform(multipart("/api/core-dump/upload")
                        .file(mf("coreFile", "core.atk.2", "ATK"))
                        .file(mf("execFile", "core.victim.1", "VICTIM")))
                .andExpect(status().isConflict());
        assertEquals("VICTIM", read("core.victim.1"));
        assertFalse(new File(dumpDir, "core.atk.2").exists(), "실행 파일이 거부되면 코어도 저장하지 않는다");
        assertTrue(pairings.isEmpty());
        assertNoUploadTemps();
    }

    @Test
    @DisplayName("다른 코어가 쓰는 실행 파일과 이름이 같고 내용이 다르면 409 — 그 실행 파일은 그대로다")
    void sharedExecDifferentContentRejected() throws Exception {
        put("core.java.1", "C1");
        put("java", "J1");
        pairings.put("core.java.1", "java");
        mvc.perform(multipart("/api/core-dump/upload")
                        .file(mf("coreFile", "core.java.2", "C2"))
                        .file(mf("execFile", "java", "J2-tampered")))
                .andExpect(status().isConflict());
        assertEquals("J1", read("java"));
        assertFalse(pairings.containsKey("core.java.2"));
    }

    @Test
    @DisplayName("같은 내용의 실행 파일은 기존 파일을 재사용해 연결한다(같은 프로그램의 코어 여러 개)")
    void sharedExecSameContentReused() throws Exception {
        put("core.java.1", "C1");
        put("java", "J1");
        pairings.put("core.java.1", "java");
        mvc.perform(multipart("/api/core-dump/upload")
                        .file(mf("coreFile", "core.java.2", "C2"))
                        .file(mf("execFile", "java", "J1")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.executableName").value("java"));
        assertEquals("C2", read("core.java.2"));
        assertEquals("J1", read("java"));
        assertEquals("java", pairings.get("core.java.2"));
        assertNoUploadTemps();
    }

    @Test
    @DisplayName("새 이름이면 코어와 실행 파일을 그대로 둔다")
    void freshUploadStored() throws Exception {
        mvc.perform(multipart("/api/core-dump/upload")
                        .file(mf("coreFile", "core.app.7", "C"))
                        .file(mf("execFile", "app", "E")))
                .andExpect(status().isOk());
        assertEquals("C", read("core.app.7"));
        assertEquals("E", read("app"));
        assertEquals("app", pairings.get("core.app.7"));
        assertNoUploadTemps();
    }

    @Test
    @DisplayName("첨부: 이 코어에만 연결된 실행 파일은 새 내용으로 바꿀 수 있다")
    void attachReplacesOwnExec() throws Exception {
        put("core.app.7", "C");
        put("app", "E1");
        pairings.put("core.app.7", "app");
        mvc.perform(multipart("/api/core-dump/{f}/exec", "core.app.7").file(mf("execFile", "app", "E2")))
                .andExpect(status().isOk());
        assertEquals("E2", read("app"));
        assertNoUploadTemps();
    }

    @Test
    @DisplayName("첨부: 서버의 다른 코어를 실행 파일로 고르면 409, 코어 자신은 400")
    void attachExistingCoreRejected() throws Exception {
        put("core.app.7", "C");
        put("core.victim.1", "V");
        mvc.perform(multipart("/api/core-dump/{f}/exec", "core.app.7").param("execFilename", "core.victim.1"))
                .andExpect(status().isConflict());
        mvc.perform(multipart("/api/core-dump/{f}/exec", "core.app.7").param("execFilename", "core.app.7"))
                .andExpect(status().isBadRequest());
        assertTrue(pairings.isEmpty(), "남의 코어가 실행 파일로 연결되면 목록에서 숨겨지고 함께 지워진다");

        // 실행 파일(.exec 또는 다른 코어에 연결된 것)은 그대로 고를 수 있다
        put("tool.exec", "T");
        mvc.perform(multipart("/api/core-dump/{f}/exec", "core.app.7").param("execFilename", "tool.exec"))
                .andExpect(status().isOk());
        assertEquals("tool.exec", pairings.get("core.app.7"));
    }

    @Test
    @DisplayName("없는 코어 이름으로 라이브러리 번들을 올리면 404 — 번들 디렉토리를 만들지 않는다")
    void libsForMissingCoreRejected() throws Exception {
        mvc.perform(multipart("/api/core-dump/{f}/libs", "core.future.9")
                        .file(mf("bundleFile", "libfoo.so", "ELF")))
                .andExpect(status().isNotFound());
        assertFalse(new File(tmp.toFile(), "sysroots/core.future.9").exists());
    }
}
