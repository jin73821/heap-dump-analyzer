package com.heapdump.analyzer.service;

import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.model.entity.ThreadDumpAnalysisEntity;
import com.heapdump.analyzer.parser.threaddump.ThreadDumpException;
import com.heapdump.analyzer.repository.ThreadDumpAnalysisRepository;
import com.heapdump.analyzer.repository.ThreadDumpResultDetailRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** 2026-12-03 원문 보기 — 고를 수 있는 파일은 그 기록의 구성 목록뿐이다. */
class ThreadDumpRawServiceTest {

    @TempDir Path root;
    private ThreadDumpAnalyzerService service;
    private final Map<String, ThreadDumpAnalysisEntity> rows = new HashMap<>();

    @BeforeEach
    void setUp() throws Exception {
        Files.createDirectories(root.resolve("dumpfiles"));
        HeapDumpConfig config = Mockito.mock(HeapDumpConfig.class);
        Mockito.when(config.getThreadDumpDumpFilesDirectory()).thenReturn(root.resolve("dumpfiles").toString());
        Mockito.when(config.getThreadDumpTmpDirectory()).thenReturn(root.resolve("tmp").toString());
        Mockito.when(config.getThreadDumpMaxFileBytes()).thenReturn(8L * 1024 * 1024);
        Mockito.when(config.getThreadDumpMaxLineChars()).thenReturn(4096);
        Mockito.when(config.getThreadDumpMaxThreadsPerSnapshot()).thenReturn(20000);
        Mockito.when(config.getThreadDumpMaxSnapshots()).thenReturn(30);
        Mockito.when(config.getThreadDumpAnalysisTimeoutMinutes()).thenReturn(10);
        ThreadDumpAnalysisRepository repo = Mockito.mock(ThreadDumpAnalysisRepository.class);
        Mockito.when(repo.findByFilename(Mockito.anyString())).thenAnswer(inv -> Optional.ofNullable(rows.get(inv.<String>getArgument(0))));
        service = new ThreadDumpAnalyzerService(config, repo, Mockito.mock(ThreadDumpResultDetailRepository.class),
                Mockito.mock(LlmConfigService.class), Mockito.mock(AiInsightManager.class));
        for (String f : new String[]{"rep.txt", "m2.txt", "other.txt"}) Files.writeString(root.resolve("dumpfiles").resolve(f), f + "-1\n" + f + "-2\n");
        ThreadDumpAnalysisEntity rep = new ThreadDumpAnalysisEntity();
        rep.setFilename("rep.txt");
        rep.setMemberFiles("[\"rep.txt\",\"m2.txt\"]");
        rep.setMemberCount(2);
        rows.put("rep.txt", rep);
    }

    @AfterEach
    void tearDown() { service.shutdown(); }

    @Test
    @DisplayName("묶음 — 기본은 첫 구성 파일, 다른 구성 파일은 고를 수 있고 목록 밖 파일은 거절")
    void combinedMembersOnly() {
        assertTrue(rows.get("rep.txt").isCombined(), "픽스처가 묶음이 아니다");
        Map<String, Object> first = service.rawPage("rep.txt", null, 1, 10);
        assertEquals("rep.txt", first.get("file"));
        assertEquals(List.of("rep.txt", "m2.txt"), first.get("files"));
        assertEquals(List.of("rep.txt-1", "rep.txt-2"), first.get("lines"));
        assertEquals(List.of("m2.txt-2"), service.rawPage("rep.txt", "m2.txt", 2, 10).get("lines"));
        assertThrows(IllegalArgumentException.class, () -> service.rawPage("rep.txt", "other.txt", 1, 10));
        assertThrows(IllegalArgumentException.class, () -> service.rawPage("rep.txt", "../dumpfiles/other.txt", 1, 10));
        assertEquals(2L, service.rawFind("rep.txt", "m2.txt", 1, "M2.TXT-2").get("line"));
    }

    @Test
    @DisplayName("단일 파일 — 기록이 없어도 그 파일 하나, 다른 파일은 거절, 쪽 크기는 상한으로 자른다, 원본이 없으면 FILE_MISSING")
    void singleFile() throws Exception {
        assertEquals(List.of("other.txt"), service.rawPage("other.txt", null, 1, 5).get("files"));
        assertThrows(IllegalArgumentException.class, () -> service.rawPage("other.txt", "rep.txt", 1, 5));
        Files.writeString(root.resolve("dumpfiles").resolve("big.txt"), "l\n".repeat(ThreadDumpAnalyzerService.RAW_PAGE_MAX + 50));
        assertEquals(ThreadDumpAnalyzerService.RAW_PAGE_MAX, ((List<?>) service.rawPage("big.txt", null, 1, 999_999).get("lines")).size());
        ThreadDumpException ex = assertThrows(ThreadDumpException.class, () -> service.rawPage("gone.txt", null, 1, 5));
        assertEquals("FILE_MISSING", ex.code());
        assertThrows(IllegalArgumentException.class, () -> service.rawFind("other.txt", null, 1, "  "));
    }
}
