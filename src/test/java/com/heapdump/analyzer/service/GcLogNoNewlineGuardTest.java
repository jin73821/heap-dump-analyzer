package com.heapdump.analyzer.service;

import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.parser.gclog.GcLogFormat;
import com.heapdump.analyzer.repository.AnalysisHistoryRepository;
import com.heapdump.analyzer.repository.DumpTransferLogRepository;
import com.heapdump.analyzer.repository.GcLogAnalysisRepository;
import com.heapdump.analyzer.repository.GcLogResultDetailRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 개행 없는 GC 로그 gz 로 앱 힙을 고갈시키지 못한다 (2026-12-19, 보안 조치 S3-002 — GC_LOG.md 함정 121).
 *
 * <p>종전 {@code BufferedReader.readLine} 은 한 줄을 끝까지 모은 뒤에 64KB 를 셌다. 583KB gz(해제 6억 바이트)로 512MB 힙이
 * 1.7초 만에 OOM 이 났다. 여기서는 업로드 판별({@code sniffFormat})·머리 읽기({@code headLines})·gz 끝 시각({@code tailOf})이
 * 해제 64MB 의 개행 없는 gz 를 받아도 짧은 결과로 끝나는지, 정상 gz 는 그대로 판별되는지, GC 코드에 {@code BufferedReader} 가
 * 다시 들어오지 않았는지를 본다.
 */
class GcLogNoNewlineGuardTest {

    @TempDir Path root;
    private GcLogAnalyzerService service;

    @BeforeEach
    void setUp() throws Exception {
        Path gcDir = Files.createDirectories(root.resolve("gclogs/dumpfiles"));
        HeapDumpConfig config = Mockito.mock(HeapDumpConfig.class);
        Mockito.when(config.getGcLogDumpFilesDirectory()).thenReturn(gcDir.toString());
        Mockito.when(config.getGcLogMaxFileBytes()).thenReturn(2L * 1024 * 1024 * 1024);
        Mockito.when(config.getGcLogMaxLineChars()).thenReturn(4096);
        Mockito.when(config.getGcLogAnalysisTimeoutMinutes()).thenReturn(10);
        Mockito.when(config.getGcLogGroupGzTailMaxBytes()).thenReturn(64L << 20);
        service = new GcLogAnalyzerService(config, Mockito.mock(GcLogAnalysisRepository.class),
                Mockito.mock(GcLogResultDetailRepository.class), Mockito.mock(AnalysisHistoryRepository.class),
                Mockito.mock(GcLogMatchService.class), Mockito.mock(LlmConfigService.class),
                Mockito.mock(AiInsightManager.class), Mockito.mock(DumpTransferLogRepository.class));
    }

    @AfterEach
    void tearDown() { service.shutdown(); }

    private File gzNoNewline(String name, long chars) throws IOException {
        File f = root.resolve(name).toFile();
        try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(f.toPath()))) {
            byte[] chunk = "A".repeat(1 << 16).getBytes(StandardCharsets.US_ASCII);
            for (long left = chars; left > 0; left -= chunk.length) out.write(chunk, 0, (int) Math.min(chunk.length, left));
        }
        return f;
    }

    @Test
    @DisplayName("업로드 판별 — 개행 없는 gz 는 '형식 아님' 으로 끝난다(한 줄로 쌓지 않는다)")
    void sniffRejectsWithoutBuffering() throws IOException {
        File bomb = gzNoNewline("bomb.log.gz", 64L << 20);
        assertTrue(bomb.length() < 1 << 20, "작은 gz 가 큰 해제본이 되는 입력이어야 한다: " + bomb.length());
        assertEquals(GcLogFormat.UNKNOWN, service.sniffFormat(bomb));
    }

    @Test
    @DisplayName("머리 읽기 — 줄 하나, 길이는 줄 상한 이하")
    void headLinesBounded() throws IOException {
        List<String> head = service.headLines(gzNoNewline("bomb2.log.gz", 64L << 20));
        assertEquals(1, head.size());
        assertTrue(head.get(0).length() <= 4096, "줄 길이: " + head.get(0).length());
    }

    @Test
    @DisplayName("gz 끝 시각 — 개행 없는 gz 도 예외 없이 '시각 없음'")
    void tailOfBounded() throws IOException {
        assertNull(service.tailOf(gzNoNewline("bomb3.log.gz", 32L << 20)).lastTsEpochMs());
    }

    @Test
    @DisplayName("정상 gz GC 로그는 그대로 UNIFIED 로 판별되고 끝 시각을 읽는다")
    void normalGzipStillWorks() throws IOException {
        File f = root.resolve("gc.log.gz").toFile();
        try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(f.toPath()))) {
            out.write(("[2026-09-14T00:52:33.485+0900][0.003s][info][gc] Using G1\r\n"
                    + "[2026-09-14T00:52:34.485+0900][1.003s][info][gc] GC(0) Pause Young (Normal) (G1 Evacuation Pause) 60M->10M(258M) 3.000ms\r\n")
                    .getBytes(StandardCharsets.UTF_8));
        }
        assertEquals(GcLogFormat.UNIFIED, service.sniffFormat(f));
        assertEquals(2, service.headLines(f).size());
        assertTrue(service.tailOf(f).lastTsEpochMs() != null, "끝 시각을 읽어야 한다");
    }

    @Test
    @DisplayName("GC 로그 코드에 BufferedReader 가 다시 들어오지 않는다 — 업로드 내용을 읽는 줄 리더는 BoundedLineReader 하나")
    void noBufferedReaderInGcCode() throws IOException {
        Path base = Paths.get("src/main/java/com/heapdump/analyzer");
        List<Path> files;
        try (Stream<Path> s = Files.list(base.resolve("parser/gclog"))) {
            files = new java.util.ArrayList<>(s.filter(p -> p.toString().endsWith(".java")).toList());
        }
        files.add(base.resolve("service/GcLogAnalyzerService.java"));
        Pattern p = Pattern.compile("new\\s+BufferedReader\\s*\\(|\\.lines\\(\\)|Files\\.readAllLines|readAllBytes");
        StringBuilder hits = new StringBuilder();
        for (Path f : files) {
            String src = Files.readString(f, StandardCharsets.UTF_8);
            Matcher m = p.matcher(src);
            while (m.find()) hits.append(f.getFileName()).append(": ").append(m.group()).append('\n');
        }
        assertEquals("", hits.toString(), "업로드 내용을 상한 없이 읽는 코드");
    }
}
