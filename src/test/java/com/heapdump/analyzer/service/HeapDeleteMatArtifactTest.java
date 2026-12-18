package com.heapdump.analyzer.service;

import com.heapdump.analyzer.config.HeapDumpConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 보안 조사 S3-008 — 힙 덤프 삭제의 'MAT 인덱스 정리'가 이름 앞부분만 같은 다른 파일을 지우지 않는다.
 * 종전엔 {@code {base}.} 로 시작하는 일반 파일을 전부 지워 {@code app.hprof} 삭제가 {@code app.prod.hprof}·
 * {@code app.20261215.hprof.gz}·{@code app.exec} 까지 지웠다(실제 클래스로 재현). 지금은 MAT 산출물 이름만 지운다.
 */
class HeapDeleteMatArtifactTest {

    @TempDir Path tmp;

    @Test
    @DisplayName("deleteFile('app.hprof') — 그 덤프와 MAT 인덱스만 지우고, 이름 앞부분이 같은 다른 덤프·파일은 남긴다")
    void deleteKeepsPrefixSiblings() throws Exception {
        Path dump = Files.createDirectories(tmp.resolve("dumpfiles"));
        HeapDumpConfig config = mock(HeapDumpConfig.class);
        when(config.getDumpFilesDirectory()).thenReturn(dump.toString());
        when(config.getHeapDumpDirectory()).thenReturn(tmp.toString());
        FileManagementService svc = new FileManagementService(config, mock(HeapAnalysisResultCache.class));

        String[] gone = {"app.hprof", "app.hprof.gz", "app.index", "app.threads", "app.a2s.index", "app.domIn.index",
                "app.o2hprof.index", "app.outbound.index"};
        String[] kept = {"app.prod.hprof", "app.20261215.hprof.gz", "app.exec", "apple.hprof", "app.prod.index",
                "app.prod.a2s.index", "app.notes.txt", "app.unknown.index"};
        for (String n : gone) Files.writeString(dump.resolve(n), n, StandardCharsets.UTF_8);
        for (String n : kept) Files.writeString(dump.resolve(n), n, StandardCharsets.UTF_8);

        svc.deleteFile("app.hprof");

        Set<String> left;
        try (Stream<Path> s = Files.list(dump)) {
            left = s.map(p -> p.getFileName().toString()).collect(Collectors.toCollection(TreeSet::new));
        }
        assertEquals(new TreeSet<>(Set.of(kept)), left);
    }

    @Test
    @DisplayName("MAT 산출물 판정 — {base}.index·{base}.threads·{base}.{종류}.index 만 참")
    void matArtifactPredicate() {
        assertTrue(FileManagementService.isMatArtifactOf("app", "app.index"));
        assertTrue(FileManagementService.isMatArtifactOf("app", "app.threads"));
        for (String k : FileManagementService.MAT_INDEX_KINDS) {
            assertTrue(FileManagementService.isMatArtifactOf("app", "app." + k + ".index"), k);
        }
        assertTrue(FileManagementService.isMatArtifactOf("app.prod", "app.prod.a2s.index"));
        assertFalse(FileManagementService.isMatArtifactOf("app", "app.hprof"));
        assertFalse(FileManagementService.isMatArtifactOf("app", "app.prod.hprof"));
        assertFalse(FileManagementService.isMatArtifactOf("app", "app.prod.index"), "다른 덤프(app.prod)의 주 인덱스");
        assertFalse(FileManagementService.isMatArtifactOf("app", "app.prod.a2s.index"));
        assertFalse(FileManagementService.isMatArtifactOf("app", "apple.index"));
        assertFalse(FileManagementService.isMatArtifactOf("app", "app.exec"));
        assertFalse(FileManagementService.isMatArtifactOf("", ".index"));
        assertFalse(FileManagementService.isMatArtifactOf(null, "app.index"));
    }

    @Test
    @DisplayName("기록 삭제(deleteHistory)도 같은 판정을 쓴다 — 접두 일치가 다시 생기지 않게")
    void deleteHistoryUsesSamePredicate() throws Exception {
        String heap = Files.readString(Path.of("src/main/java/com/heapdump/analyzer/service/HeapDumpAnalyzerService.java"));
        String fm = Files.readString(Path.of("src/main/java/com/heapdump/analyzer/service/FileManagementService.java"));
        assertTrue(heap.contains("FileManagementService.isMatArtifactOf(baseName, name)"));
        assertFalse(heap.contains("startsWith(baseName + \".\")"), "HeapDumpAnalyzerService 에 접두 일치 삭제가 남아 있다");
        assertFalse(fm.contains("name.startsWith(baseName + \".\")"), "FileManagementService 에 접두 일치 삭제가 남아 있다");
    }
}
