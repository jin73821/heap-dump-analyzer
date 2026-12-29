package com.heapdump.analyzer.controller;

import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.model.entity.GcLogAnalysisEntity;
import com.heapdump.analyzer.parser.gclog.GcLogFormat;
import com.heapdump.analyzer.parser.sosreport.SosFixtures;
import com.heapdump.analyzer.repository.SosReportAnalysisRepository;
import com.heapdump.analyzer.repository.SosReportResultDetailRepository;
import com.heapdump.analyzer.repository.ThreadDumpAnalysisRepository;
import com.heapdump.analyzer.repository.ThreadDumpResultDetailRepository;
import com.heapdump.analyzer.service.AiInsightManager;
import com.heapdump.analyzer.service.CoreDumpAnalyzerService;
import com.heapdump.analyzer.service.FileManagementService;
import com.heapdump.analyzer.service.GcLogAnalyzerService;
import com.heapdump.analyzer.service.HeapAnalysisResultCache;
import com.heapdump.analyzer.service.HeapDumpAnalyzerService;
import com.heapdump.analyzer.service.LlmConfigService;
import com.heapdump.analyzer.service.SosReportAnalyzerService;
import com.heapdump.analyzer.service.ThreadDumpAnalyzerService;
import com.heapdump.analyzer.util.DuplicateNameException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 같은 이름 업로드 (2026-12-23, v2.8.1) — 동시에 올려도 먼저 저장된 파일을 덮어쓰거나 지우지 않고, 겹치면 시각을 붙인 이름을 제안한다.
 */
class UploadSameNameTest {

    private static final String STAMPED = "_\\d{14}";

    @TempDir Path root;
    private HeapDumpConfig config;
    private final HeapDumpAnalyzerService heapSvc = Mockito.mock(HeapDumpAnalyzerService.class);

    @BeforeEach
    void setUp() throws IOException {
        config = Mockito.mock(HeapDumpConfig.class);
        for (String k : List.of("heap", "core", "gc", "thd", "sos")) Files.createDirectories(root.resolve(k).resolve("dumpfiles"));
        Mockito.when(config.getHeapDumpDirectory()).thenReturn(root.resolve("heap").toString());
        Mockito.when(config.getDumpFilesDirectory()).thenReturn(dir("heap").toString());
        Mockito.when(config.getCoreDumpDirectory()).thenReturn(root.resolve("core").toString());
        Mockito.when(config.getGcLogDumpFilesDirectory()).thenReturn(dir("gc").toString());
        Mockito.when(config.getGcLogMaxFileBytes()).thenReturn(1L << 30);
        Mockito.when(config.getThreadDumpDumpFilesDirectory()).thenReturn(dir("thd").toString());
        Mockito.when(config.getThreadDumpTmpDirectory()).thenReturn(root.resolve("thd/tmp").toString());
        Mockito.when(config.getThreadDumpMaxFileBytes()).thenReturn(1L << 30);
        Mockito.when(config.getThreadDumpMaxLineChars()).thenReturn(4096);
        Mockito.when(config.getSosReportDumpFilesDirectory()).thenReturn(dir("sos").toString());
        Mockito.when(config.getSosReportTmpDirectory()).thenReturn(root.resolve("sos/tmp").toString());
        Mockito.when(config.getSosReportMaxFileBytes()).thenReturn(1L << 30);
        Mockito.when(config.getSosReportExtractMaxEntries()).thenReturn(10_000);
        Mockito.when(config.getSosReportExtractMaxBytes()).thenReturn(1L << 30);
        Mockito.when(config.getSosReportExtractMaxFileBytes()).thenReturn(1L << 30);
        Mockito.when(config.getSosReportXzMemoryKb()).thenReturn(98_304);
    }

    private Path dir(String kind) { return root.resolve(kind).resolve("dumpfiles"); }

    private static long filesIn(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) return 0;
        try (var s = Files.list(dir)) { return s.count(); }
    }

    // ── 동시 업로드 ─────────────────────────────────────────────

    /** 두 업로드를 같은 순간에 시작한다. 매번 정확히 하나만 저장돼야 한다. */
    private void race(int rounds, Path stored, Callable<Boolean> upload) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < rounds; i++) {
                Files.deleteIfExists(stored);
                CyclicBarrier gate = new CyclicBarrier(2);
                Callable<Boolean> one = () -> { gate.await(5, TimeUnit.SECONDS); return upload.call(); };
                Future<Boolean> a = pool.submit(one), b = pool.submit(one);
                assertTrue(a.get(20, TimeUnit.SECONDS) ^ b.get(20, TimeUnit.SECONDS), i + "회차: 정확히 하나만 성공해야 한다");
                assertTrue(Files.isRegularFile(stored), i + "회차: 성공했다고 답한 파일이 없다");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private GcLogAnalyzerService gcService() throws IOException {
        GcLogAnalyzerService gc = Mockito.mock(GcLogAnalyzerService.class);
        Mockito.when(gc.validateGcLogFilename(anyString())).thenAnswer(inv -> inv.getArgument(0));
        Mockito.when(gc.dumpFilesDir()).thenReturn(dir("gc").toFile());
        Mockito.when(gc.tmpDir()).thenReturn(root.resolve("gc/tmp").toFile());
        Mockito.when(gc.sniffFormat(any())).thenAnswer(inv ->
                Files.readString(inv.<File>getArgument(0).toPath()).startsWith("[") ? GcLogFormat.UNIFIED : GcLogFormat.UNKNOWN);
        Mockito.when(gc.registerUploaded(anyString(), anyLong(), any(), any(), any())).thenReturn(new GcLogAnalysisEntity());
        return gc;
    }

    /** 두 요청이 모두 중복 확인을 지난 뒤 받게 해, 가장 나쁜 순서를 만든다. */
    private static MockMultipartFile gated(String body, CyclicBarrier gate, long delayMs) {
        return new MockMultipartFile("gcLogFile", "gc.log", "text/plain", body.getBytes(StandardCharsets.UTF_8)) {
            @Override public void transferTo(File dest) throws IOException {
                try {
                    gate.await(5, TimeUnit.SECONDS);
                    Thread.sleep(delayMs);
                } catch (Exception e) { throw new IOException(e); }
                Files.write(dest.toPath(), getBytes());
            }
        };
    }

    @Test
    @DisplayName("GC 로그: 뒤 요청이 덮어쓰지도, 형식 거부로 앞 사람의 파일을 지우지도 않는다")
    void gcLogLoserNeverTouchesWinner() throws Exception {
        GcLogApiController api = new GcLogApiController(gcService(), null, null, null, config);
        for (String second : List.of("[2.0s][info][gc] B\n", "GC 로그 아님")) {
            Files.deleteIfExists(dir("gc").resolve("gc.log"));
            CyclicBarrier gate = new CyclicBarrier(2);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<ResponseEntity<Map<String, Object>>> a = pool.submit(() -> api.upload(gated("[1.0s][info][gc] A\n", gate, 0), "h", null, null));
                Future<ResponseEntity<Map<String, Object>>> b = pool.submit(() -> api.upload(gated(second, gate, 300), "h", null, null));
                assertEquals(200, a.get(10, TimeUnit.SECONDS).getStatusCode().value());
                ResponseEntity<Map<String, Object>> lost = b.get(10, TimeUnit.SECONDS);
                assertEquals(second.startsWith("[") ? 409 : 400, lost.getStatusCode().value());
                if (second.startsWith("[")) assertTrue(String.valueOf(lost.getBody().get("suggestedName")).matches("gc" + STAMPED + "\\.log"));
            } finally {
                pool.shutdownNow();
            }
            assertEquals("[1.0s][info][gc] A\n", Files.readString(dir("gc").resolve("gc.log")), "먼저 저장된 파일이 그대로여야 한다");
            assertEquals(0, filesIn(root.resolve("gc/tmp")), "임시 파일이 남았다");
        }
    }

    @Test
    @DisplayName("스레드 덤프: 동시 업로드 150회 모두 하나만 저장")
    void threadDumpRace() throws Exception {
        ThreadDumpAnalysisRepository repo = Mockito.mock(ThreadDumpAnalysisRepository.class);
        Mockito.when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        ThreadDumpAnalyzerService svc = new ThreadDumpAnalyzerService(config, repo, Mockito.mock(ThreadDumpResultDetailRepository.class),
                Mockito.mock(LlmConfigService.class), Mockito.mock(AiInsightManager.class));
        byte[] body;
        try (InputStream in = getClass().getResourceAsStream("/threaddump/jdk21-truncated.txt")) { body = in.readAllBytes(); }
        try {
            race(150, dir("thd").resolve("same.txt"), () -> {
                try {
                    svc.storeUpload("same.txt", body.length, d -> Files.write(d.toPath(), body), "t", null);
                    return true;
                } catch (ThreadDumpAnalyzerService.UploadRejectedException e) {
                    assertEquals("DUPLICATE_NAME", e.code());
                    return false;
                }
            });
        } finally {
            svc.shutdown();
        }
    }

    @Test
    @DisplayName("sosreport: 동시 업로드 150회 모두 하나만 저장")
    void sosReportRace() throws Exception {
        SosReportAnalysisRepository repo = Mockito.mock(SosReportAnalysisRepository.class);
        Mockito.when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        SosReportAnalyzerService svc = new SosReportAnalyzerService(config, repo, Mockito.mock(SosReportResultDetailRepository.class),
                Mockito.mock(LlmConfigService.class), Mockito.mock(AiInsightManager.class));
        byte[] body = SosFixtures.tarOf(new LinkedHashMap<>()).xz();
        try {
            race(150, dir("sos").resolve("sosreport-a.tar.xz"), () -> {
                try {
                    svc.storeUpload("sosreport-a.tar.xz", body.length, d -> Files.write(d.toPath(), body), "t");
                    return true;
                } catch (SosReportAnalyzerService.UploadRejectedException e) {
                    assertEquals("DUPLICATE_NAME", e.code());
                    return false;
                }
            });
        } finally {
            svc.shutdown();
        }
    }

    // ── 힙 덤프 ─────────────────────────────────────────────────

    private FileManagementService heap() { return new FileManagementService(config, new HeapAnalysisResultCache()); }

    private static MockMultipartFile heapFile(String name, String body) {
        return new MockMultipartFile("file", name, null, body.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("힙: X.hprof 와 X.hprof.gz 는 어느 쪽이 먼저든 같은 이름 — 둘이 함께 있으면 .gz 가 중복본으로 지워진다")
    void heapGzPairBothWays() throws Exception {
        FileManagementService fm = heap();
        fm.uploadFile(heapFile("app.hprof", "1"), false);
        fm.uploadFile(heapFile("web.hprof.gz", "1"), false);
        for (String[] c : new String[][]{{"app.hprof.gz", "app" + STAMPED + "\\.hprof\\.gz"}, {"web.hprof", "web" + STAMPED + "\\.hprof"},
                {"web.hprof.gz", "web" + STAMPED + "(_\\d+)?\\.hprof\\.gz"}}) {
            assertEquals("DUPLICATE_NAME", fm.checkDuplicate(c[0], 999, "x").get("status"), c[0]);
            DuplicateNameException e = assertThrows(DuplicateNameException.class, () -> fm.uploadFile(heapFile(c[0], "2"), false), c[0]);
            assertTrue(e.suggestedName().matches(c[1]), e.suggestedName());
            assertEquals(e.suggestedName(), fm.uploadFile(heapFile(e.suggestedName(), "2"), false), "제안한 이름은 그대로 올라가야 한다");
        }
        assertEquals("1", Files.readString(dir("heap").resolve("app.hprof")));
    }

    @Test
    @DisplayName("힙: X.hprof 와 X.hprof.gz 를 동시에 올려도 하나만 저장")
    void heapPairRace() throws Exception {
        FileManagementService fm = heap();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 150; i++) {
                String base = "r" + i + ".hprof";
                CyclicBarrier gate = new CyclicBarrier(2);
                List<Future<Boolean>> fs = List.of(base, base + ".gz").stream().map(n -> pool.submit(() -> {
                    gate.await(5, TimeUnit.SECONDS);
                    try { fm.uploadFile(heapFile(n, n), false); return true; }
                    catch (DuplicateNameException e) { return false; }
                })).toList();
                assertTrue(fs.get(0).get(10, TimeUnit.SECONDS) ^ fs.get(1).get(10, TimeUnit.SECONDS), i + "회차");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("힙: 저장 중 끊기면 아무것도 남지 않고, 받는 동안 목록에 보이지 않으며, 같은 이름으로 다시 올릴 수 있다")
    void heapPartialLeavesNothing() throws Exception {
        FileManagementService fm = heap();
        boolean[] listed = {false};
        MockMultipartFile broken = new MockMultipartFile("file", "cut.hprof", null, new byte[]{1}) {
            @Override public InputStream getInputStream() {
                return new InputStream() {
                    int n;
                    @Override public int read() throws IOException {
                        if (n++ < 20_000) return 7;
                        listed[0] = !fm.listFiles(true).isEmpty();
                        throw new IOException("No space left on device");
                    }
                };
            }
        };
        assertThrows(IOException.class, () -> fm.uploadFile(broken, false));
        assertFalse(listed[0], "받는 중인 파일이 목록에 보인다");
        assertEquals(0, filesIn(dir("heap")));
        assertEquals(0, filesIn(root.resolve("heap/tmp")));
        assertEquals("cut.hprof", fm.uploadFile(heapFile("cut.hprof", "ok"), false));
    }

    @Test
    @DisplayName("힙 업로드 API: 같은 이름이면 409 + 바꿀 이름")
    void heapApiAnswersConflict() throws Exception {
        HeapDumpAnalyzerService svc = Mockito.mock(HeapDumpAnalyzerService.class);
        Mockito.when(svc.uploadFile(any(), any())).thenThrow(new DuplicateNameException("같은 이름", "a_20261223101010.hprof"));
        MockMvcBuilders.standaloneSetup(new HeapFileApiController(svc, null, null)).build()
                .perform(multipart("/api/upload").file(heapFile("a.hprof", "1")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DUPLICATE_NAME"))
                .andExpect(jsonPath("$.suggestedName").value("a_20261223101010.hprof"));
    }

    // ── 파일은 지웠는데 분석 결과가 남은 이름 ──────────────────────

    private static org.springframework.security.core.Authentication user(String role) {
        return new org.springframework.security.authentication.UsernamePasswordAuthenticationToken("kim", "n/a",
                List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_" + role)));
    }

    @Test
    @DisplayName("힙: 분석 결과가 남은 이름은 그대로 저장하지 않는다 — 지우기를 고르면 넣기 직전에 지우고, 못 지우면 넣지 않는다")
    void preservedAnalysisNeedsChoice() throws Exception {
        FileManagementService fm = heap();
        java.util.Set<String> left = new java.util.HashSet<>(List.of("old.hprof"));
        DuplicateNameException e = assertThrows(DuplicateNameException.class,
                () -> fm.uploadFile(heapFile("old.hprof", "2"), false, left::contains, null));
        assertTrue(e.preservedAnalysis() && e.suggestedName().matches("old" + STAMPED + "\\.hprof"), e.suggestedName());
        assertEquals(0, filesIn(dir("heap")));

        IOException stuck = assertThrows(IOException.class, () -> fm.uploadFile(heapFile("old.hprof", "2"), false, left::contains, n -> { }));
        assertTrue(stuck.getMessage().contains("지우지 못해"), stuck.getMessage());
        assertThrows(IOException.class, () -> fm.uploadFile(heapFile("old.hprof", "2"), false, left::contains, n -> { throw new IllegalStateException("DB"); }));
        assertEquals(0, filesIn(dir("heap")), "옛 결과가 남은 채 파일이 들어갔다");

        assertEquals("old.hprof", fm.uploadFile(heapFile("old.hprof", "2"), false, left::contains, n -> {
            assertFalse(Files.exists(dir("heap").resolve(n)), "파일을 넣은 뒤에 지우면 그 사이 옛 결과가 보인다");
            left.remove(n);
        }));
        // 파일이 있으면 지우기를 골랐어도 겹친 이름이다 — 있는 파일의 분석을 지우지 않는다
        DuplicateNameException exists = assertThrows(DuplicateNameException.class,
                () -> fm.uploadFile(heapFile("old.hprof", "3"), false, "old.hprof"::equals, n -> fail("있는 파일의 분석을 지웠다")));
        assertFalse(exists.preservedAnalysis());
    }

    @Test
    @DisplayName("힙: 남은 결과 판정 — 분석한 적 있는 기록·상세·진행 중만. 업로드만 된 기록은 아니고, .gz 는 목록 이름으로 본다")
    void preservedAnalysisRule() {
        HeapDumpAnalyzerService svc = Mockito.mock(HeapDumpAnalyzerService.class, Mockito.CALLS_REAL_METHODS);
        com.heapdump.analyzer.repository.AnalysisHistoryRepository history = Mockito.mock(com.heapdump.analyzer.repository.AnalysisHistoryRepository.class);
        com.heapdump.analyzer.repository.AnalysisResultDetailRepository detail = Mockito.mock(com.heapdump.analyzer.repository.AnalysisResultDetailRepository.class);
        org.springframework.test.util.ReflectionTestUtils.setField(svc, "analysisHistoryRepository", history);
        org.springframework.test.util.ReflectionTestUtils.setField(svc, "resultDetailRepository", detail);
        org.springframework.test.util.ReflectionTestUtils.setField(svc, "activeTasks", new java.util.concurrent.ConcurrentHashMap<>());
        for (String[] c : new String[][]{{"done.hprof", "SUCCESS"}, {"err.hprof", "ERROR"}, {"new.hprof", "NOT_ANALYZED"}}) {
            com.heapdump.analyzer.model.entity.AnalysisHistoryEntity e = new com.heapdump.analyzer.model.entity.AnalysisHistoryEntity();
            e.setStatus(c[1]);
            Mockito.when(history.findByFilename(c[0])).thenReturn(java.util.Optional.of(e));
        }
        Mockito.when(detail.existsByFilename("detail.hprof")).thenReturn(true);
        assertTrue(svc.hasPreservedAnalysis("done.hprof") && svc.hasPreservedAnalysis("done.hprof.gz"));
        assertTrue(svc.hasPreservedAnalysis("err.hprof") && svc.hasPreservedAnalysis("detail.hprof"));
        assertFalse(svc.hasPreservedAnalysis("new.hprof") || svc.hasPreservedAnalysis("none.hprof"));
    }

    @Test
    @DisplayName("힙 업로드 API: 남은 결과 삭제는 ADMIN 만(S2-001), 목록 이름의 기록만 지우고, 분석 중이면 지우지 않는다")
    void purgeOnUploadIsAdminOnly() throws Exception {
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new HeapFileApiController(heapSvc, null, null)).build();
        mvc.perform(multipart("/api/upload").file(heapFile("old.hprof.gz", "1")).param("replaceAnalysis", "true").principal(user("USER")))
                .andExpect(status().isForbidden());
        Mockito.verify(heapSvc, Mockito.never()).uploadFile(any(), any());

        org.mockito.ArgumentCaptor<java.util.function.Consumer<String>> purge = org.mockito.ArgumentCaptor.captor();
        Mockito.when(heapSvc.uploadFile(any(), purge.capture())).thenReturn("old.hprof.gz");
        mvc.perform(multipart("/api/upload").file(heapFile("old.hprof.gz", "1")).param("replaceAnalysis", "true").principal(user("ADMIN")))
                .andExpect(status().isOk());
        purge.getValue().accept("old.hprof.gz");
        Mockito.verify(heapSvc).deleteHistoryRecordOnly("old.hprof");
        Mockito.when(heapSvc.isInProgress("old.hprof")).thenReturn(true);
        assertThrows(IllegalStateException.class, () -> purge.getValue().accept("old.hprof.gz"));

        // 고르지 않은 업로드는 지우는 동작을 넘기지 않는다
        mvc.perform(multipart("/api/upload").file(heapFile("b.hprof", "1")).principal(user("ADMIN"))).andExpect(status().isOk());
        assertNull(purge.getValue());

        Mockito.reset(heapSvc);
        Mockito.when(heapSvc.uploadFile(any(), any())).thenThrow(new DuplicateNameException("남음", "old_1.hprof", true));
        for (String role : List.of("USER", "ADMIN")) {
            mvc.perform(multipart("/api/upload").file(heapFile("old.hprof", "1")).principal(user(role))).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.preserved").value(true)).andExpect(jsonPath("$.canDelete").value("ADMIN".equals(role)));
        }
    }

    @Test
    @DisplayName("확인 API: 결과만 남은 힙 이름은 preserved — 지우기는 ADMIN 에게만, 분석 중이면 누구에게도 제안하지 않는다")
    void checkNamesPreserved() throws Exception {
        Mockito.when(heapSvc.hasPreservedAnalysis("old.hprof")).thenReturn(true);
        Mockito.when(heapSvc.findHistoryEntity(anyString())).thenReturn(java.util.Optional.empty());
        CoreDumpAnalyzerService core = Mockito.mock(CoreDumpAnalyzerService.class);
        Mockito.when(core.dumpFilesDir()).thenReturn(dir("core").toFile());
        String body = "{\"items\":[" + item("heapdump", "old.hprof", 1) + "," + item("gclog", "old.hprof", 1) + "]}";
        for (String who : List.of("USER", "ADMIN", "ADMIN-analyzing")) {
            Mockito.when(heapSvc.isInProgress("old.hprof")).thenReturn(who.endsWith("analyzing"));
            names(core).perform(post("/api/upload/check-names").principal(user(who.replace("-analyzing", ""))).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.results[0].exists").value(false)).andExpect(jsonPath("$.results[0].preserved").value(true))
                    .andExpect(jsonPath("$.results[0].canDelete").value("ADMIN".equals(who)))
                    .andExpect(jsonPath("$.results[0].suggestedName").value(org.hamcrest.Matchers.matchesPattern("old" + STAMPED + "\\.hprof")))
                    .andExpect(jsonPath("$.results[1].preserved").doesNotExist());
        }
    }

    // ── 전송 전 이름 확인 ────────────────────────────────────────

    private MockMvc names(CoreDumpAnalyzerService core) {
        return MockMvcBuilders.standaloneSetup(new UploadNameController(config, core, heapSvc)).build();
    }

    private static String item(String type, String name, long size) {
        return "{\"type\":\"" + type + "\",\"filename\":\"" + name + "\",\"size\":" + size + "}";
    }

    @Test
    @DisplayName("확인 API: 유형별 저장소를 보고, 겹친 것만 시각을 붙인 이름을 준다")
    void checkNamesPerStore() throws Exception {
        CoreDumpAnalyzerService core = Mockito.mock(CoreDumpAnalyzerService.class);
        Mockito.when(core.dumpFilesDir()).thenReturn(dir("core").toFile());
        for (String f : List.of("heap/dumpfiles/a.hprof", "core/dumpfiles/core.1234", "gc/dumpfiles/gc.log.0", "thd/dumpfiles/jstack.txt",
                "sos/dumpfiles/sosreport-a.tar.xz")) Files.writeString(root.resolve(f), "x");
        names(core).perform(post("/api/upload/check-names").contentType(MediaType.APPLICATION_JSON).content("{\"items\":["
                        + String.join(",", item("heapdump", "a.hprof.gz", 1), item("coredump", "core.1234", 1), item("gclog", "gc.log.0", 1),
                        item("threaddump", "jstack.txt", 1), item("sosreport", "sosreport-a.tar.xz", 1), item("gclog", "a.hprof", 1)) + "]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].suggestedName").value(org.hamcrest.Matchers.matchesPattern("a" + STAMPED + "\\.hprof\\.gz")))
                .andExpect(jsonPath("$.results[1].suggestedName").value(org.hamcrest.Matchers.matchesPattern("core\\.1234" + STAMPED)))
                .andExpect(jsonPath("$.results[2].suggestedName").value(org.hamcrest.Matchers.matchesPattern("gc" + STAMPED + "\\.log\\.0")))
                .andExpect(jsonPath("$.results[3].suggestedName").value(org.hamcrest.Matchers.matchesPattern("jstack" + STAMPED + "\\.txt")))
                .andExpect(jsonPath("$.results[4].suggestedName").value(org.hamcrest.Matchers.matchesPattern("sosreport-a" + STAMPED + "\\.tar\\.xz")))
                .andExpect(jsonPath("$.results[5].exists").value(false))
                .andExpect(jsonPath("$.results[5].suggestedName").doesNotExist());
    }

    @Test
    @DisplayName("확인 API: 한 묶음 안에서 겹치는 이름도 가르고, 잘못된 이름은 업로드 API 에 맡긴다")
    void checkNamesWithinBatch() throws Exception {
        CoreDumpAnalyzerService core = Mockito.mock(CoreDumpAnalyzerService.class);
        Mockito.when(core.dumpFilesDir()).thenReturn(dir("core").toFile());
        names(core).perform(post("/api/upload/check-names").contentType(MediaType.APPLICATION_JSON).content("{\"items\":["
                        + String.join(",", item("gclog", "gc.log", 1), item("gclog", "gc.log", 2), item("heapdump", "b.hprof", 1),
                        item("heapdump", "b.hprof.gz", 1), item("gclog", "..", 1)) + "]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].exists").value(false)).andExpect(jsonPath("$.results[1].exists").value(true))
                .andExpect(jsonPath("$.results[2].exists").value(false)).andExpect(jsonPath("$.results[3].exists").value(true))
                .andExpect(jsonPath("$.results[4].exists").value(false));
    }

    // ── 화면 배선 ───────────────────────────────────────────────

    @Test
    @DisplayName("업로드 화면 6곳이 upload-name.js 를 먼저 싣고, 전송 전 확인과 409 뒤 확인을 모두 거친다")
    void everyUploadScreenAsks() throws IOException {
        Map<String, String> pages = new LinkedHashMap<>();
        pages.put("index", "upload-queue");
        pages.put("files", "upload-queue");
        pages.put("gc-log/index", "gc-log-index");
        pages.put("thread-dump/index", "thread-dump-index");
        pages.put("sosreport/index", "sosreport-index");
        pages.put("core-dump/index", "core-dump-index");
        for (Map.Entry<String, String> p : pages.entrySet()) {
            String html = Files.readString(Path.of("src/main/resources/templates/" + p.getKey() + ".html"));
            int dep = html.indexOf("/js/upload-name.js"), use = html.indexOf("/js/" + p.getValue() + ".js?v=");
            assertTrue(dep > 0 && dep < use, p.getKey() + " 가 upload-name.js 를 먼저 싣지 않는다");
            String js = Files.readString(Path.of("src/main/resources/static/js/" + p.getValue() + ".js"));
            assertTrue(js.contains("UploadName.resolve("), p.getValue() + " 가 전송 전에 이름을 확인하지 않는다");
            assertTrue(js.contains("UploadName.askAfterConflict("), p.getValue() + " 가 409 뒤에 이름을 묻지 않는다");
        }
    }
}
