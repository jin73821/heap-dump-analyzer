package com.heapdump.analyzer.service;

import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.repository.AiChatMessageRepository;
import com.heapdump.analyzer.repository.AiChatSessionRepository;
import com.heapdump.analyzer.repository.AiInsightRepository;
import com.heapdump.analyzer.repository.AnalysisHistoryRepository;
import com.heapdump.analyzer.repository.AnalysisResultDetailRepository;
import com.heapdump.analyzer.repository.DominatorRefsRepository;
import com.heapdump.analyzer.util.UserFacingException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 힙 덤프 삭제 실패를 성공으로 알리지 않는다 (보안 조치 S6-005, 함정 151).
 * 지워지지 않는 파일은 비어 있지 않은 디렉토리로 흉내 낸다 — root 로 도는 시험에서는 권한으로 막을 수 없다.
 */
class HeapDeleteFailureTest {

    @TempDir Path root;
    private Path dumps, results;
    private FileManagementService files;
    private HeapDumpAnalyzerService heap;
    private AnalysisHistoryRepository history;

    @BeforeEach
    void setUp() throws Exception {
        dumps = Files.createDirectories(root.resolve("dumpfiles"));
        results = Files.createDirectories(root.resolve("data"));
        Files.createDirectories(root.resolve("tmp"));
        HeapDumpConfig config = Mockito.mock(HeapDumpConfig.class);
        Mockito.when(config.getHeapDumpDirectory()).thenReturn(root.toString());
        Mockito.when(config.getDumpFilesDirectory()).thenReturn(dumps.toString());
        Mockito.when(config.getDataDirectory()).thenReturn(results.toString());
        files = new FileManagementService(config, Mockito.mock(HeapAnalysisResultCache.class));
        history = Mockito.mock(AnalysisHistoryRepository.class);
        // 생성자 의존성이 30개가 넘어 필요한 필드만 채운다
        heap = Mockito.mock(HeapDumpAnalyzerService.class, Mockito.CALLS_REAL_METHODS);
        set("config", config);
        set("fileMgmt", files);
        set("analysisHistoryRepository", history);
        set("resultDetailRepository", Mockito.mock(AnalysisResultDetailRepository.class));
        set("dominatorRefsRepository", Mockito.mock(DominatorRefsRepository.class));
        set("aiInsightRepository", Mockito.mock(AiInsightRepository.class));
        set("aiChatSessionRepository", Mockito.mock(AiChatSessionRepository.class));
        set("aiChatMessageRepository", Mockito.mock(AiChatMessageRepository.class));
        set("resultCache", Mockito.mock(HeapAnalysisResultCache.class));
        set("domRefSidecarCache", new ConcurrentHashMap<>());
    }

    private void set(String field, Object v) { ReflectionTestUtils.setField(heap, field, v); }

    private Path undeletable(String name) throws Exception {
        Files.createDirectories(dumps.resolve(name));
        Files.writeString(dumps.resolve(name).resolve("x"), "x");
        return dumps.resolve(name);
    }

    @Test
    @DisplayName("기록 삭제 — 압축본이 남으면 던지고(DB 는 되돌려진다) 분석 결과 디렉토리를 건드리지 않는다")
    void historyDeleteFailsWhenDumpRemains() throws Exception {
        Files.writeString(dumps.resolve("a.hprof"), "dump");
        undeletable("a.hprof.gz");
        Files.createDirectories(results.resolve("a.hprof"));
        UserFacingException e = assertThrows(UserFacingException.class, () -> heap.deleteHistory("a.hprof", true, false, null));
        assertTrue(e.getMessage().contains("a.hprof.gz") && !e.getMessage().contains(root.toString()), e.getMessage());
        assertTrue(Files.isDirectory(results.resolve("a.hprof")));
        assertNotNull(HeapDumpAnalyzerService.class.getMethod("deleteHistory", String.class, boolean.class, boolean.class, String.class)
                .getAnnotation(org.springframework.transaction.annotation.Transactional.class), "던졌을 때 되돌릴 트랜잭션이 있어야 한다");
    }

    @Test
    @DisplayName("기록 삭제 — DB 오류면 파일을 지우기 전에 멈춘다")
    void dbErrorKeepsFiles() throws Exception {
        Files.writeString(dumps.resolve("a.hprof"), "dump");
        Mockito.doThrow(new DataAccessResourceFailureException("down")).when(history).flush();
        assertThrows(DataAccessResourceFailureException.class, () -> heap.deleteHistory("a.hprof", true, false, null));
        assertTrue(Files.exists(dumps.resolve("a.hprof")));
    }

    @Test
    @DisplayName("기록 삭제 정상 — 원본·압축본·결과를 모두 지운다")
    void historyDeleteOk() throws Exception {
        Files.writeString(dumps.resolve("a.hprof"), "dump");
        Files.writeString(dumps.resolve("a.hprof.gz"), "dump");
        Files.writeString(Files.createDirectories(results.resolve("a.hprof/sub")).resolve("mat.log"), "x");
        heap.deleteHistory("a.hprof", true, false, null);
        assertEquals(0, dumps.toFile().list().length);
        assertFalse(Files.exists(results.resolve("a.hprof")));
        Mockito.verify(history).deleteByFilename("a.hprof");
    }

    @Test
    @DisplayName("파일만 삭제 — 압축본이 남으면 성공으로 끝내지 않는다")
    void fileDeleteFails() throws Exception {
        Files.writeString(dumps.resolve("b.hprof"), "dump");
        undeletable("b.hprof.gz");
        UserFacingException e = assertThrows(UserFacingException.class, () -> files.deleteFile("b.hprof"));
        assertTrue(e.getMessage().contains("b.hprof.gz"), e.getMessage());
        assertFalse(Files.exists(dumps.resolve("b.hprof")), "지울 수 있는 것은 지운다");
    }
}
