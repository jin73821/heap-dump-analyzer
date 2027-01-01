package com.heapdump.analyzer.service;

import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.model.SosReportResult;
import com.heapdump.analyzer.model.entity.SosReportAnalysisEntity;
import com.heapdump.analyzer.model.entity.SosReportResultDetailEntity;
import com.heapdump.analyzer.parser.sosreport.SosException;
import com.heapdump.analyzer.parser.sosreport.SosFixtures;
import com.heapdump.analyzer.repository.SosReportAnalysisRepository;
import com.heapdump.analyzer.repository.SosReportResultDetailRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * sosreport 서비스 — 실제 실행기를 태워 업로드 → 해제 → 분석 → 저장 → 원문 열람·찾기 → 삭제를 본다.
 * 리포지토리만 메모리 맵으로 흉내 낸다. 아카이브는 {@link SosFixtures} 가 코드로 만든다.
 */
class SosReportAnalyzerServiceTest {

    @TempDir Path root;

    private HeapDumpConfig config;
    private SosReportAnalysisRepository repo;
    private SosReportResultDetailRepository detailRepo;
    private AiInsightManager ai;
    private LlmConfigService llm;
    private SosReportAnalyzerService service;
    private final Map<String, SosReportAnalysisEntity> rows = new LinkedHashMap<>();
    private final Map<String, SosReportResultDetailEntity> details = new LinkedHashMap<>();

    private static final String NAME = "sosreport-web01-2026-12-01-abcdefg.tar.xz";
    private static final String OOM_LOG =
            "Dec  1 09:00:01 web01 kernel: Out of memory: Killed process 4242 (java) total-vm:6000000kB\n"
          + "Dec  1 09:00:02 web01 sshd[1]: Accepted publickey for appuser from 192.0.2.77 port 51234\n";

    @BeforeEach
    void setUp() throws IOException {
        Files.createDirectories(root.resolve("dumpfiles"));
        config = Mockito.mock(HeapDumpConfig.class);
        Mockito.when(config.getSosReportDumpFilesDirectory()).thenReturn(root.resolve("dumpfiles").toString());
        Mockito.when(config.getSosReportTmpDirectory()).thenReturn(root.resolve("tmp").toString());
        Mockito.when(config.getSosReportMaxFileBytes()).thenReturn(4L * 1024 * 1024);
        Mockito.when(config.getSosReportExtractMaxBytes()).thenReturn(64L * 1024 * 1024);
        Mockito.when(config.getSosReportExtractMaxEntries()).thenReturn(10_000);
        Mockito.when(config.getSosReportExtractMaxFileBytes()).thenReturn(8L * 1024 * 1024);
        Mockito.when(config.getSosReportExtractMinFreeBytes()).thenReturn(1024L);
        Mockito.when(config.getSosReportXzMemoryKb()).thenReturn(98_304);
        Mockito.when(config.getSosReportAnalysisTimeoutMinutes()).thenReturn(5);
        Mockito.when(config.isSosReportXsosEnabled()).thenReturn(true);
        Mockito.when(config.getSosReportXsosPath()).thenReturn(root.resolve("no-xsos").toString());
        Mockito.when(config.getSosReportXsosArgs()).thenReturn("");
        Mockito.when(config.getSosReportXsosTimeoutSeconds()).thenReturn(10);
        Mockito.when(config.getSosReportViewChunkBytes()).thenReturn(4096);
        Mockito.when(config.getSosReportSearchMaxHits()).thenReturn(10);
        Mockito.when(config.getSosReportSearchTimeoutSeconds()).thenReturn(30);

        repo = Mockito.mock(SosReportAnalysisRepository.class);
        Mockito.when(repo.findByFilename(Mockito.anyString())).thenAnswer(inv -> Optional.ofNullable(rows.get(inv.<String>getArgument(0))));
        Mockito.when(repo.save(Mockito.any(SosReportAnalysisEntity.class))).thenAnswer(inv -> {
            SosReportAnalysisEntity e = inv.getArgument(0);
            if (e.getId() == null) e.setId((long) (rows.size() + 1));
            synchronized (rows) { rows.put(e.getFilename(), e); }
            return e;
        });
        Mockito.when(repo.findAllByOrderByCreatedAtDesc()).thenAnswer(inv -> new ArrayList<>(rows.values()));
        Mockito.when(repo.findByStatus(Mockito.anyString())).thenAnswer(inv ->
                rows.values().stream().filter(e -> inv.getArgument(0).equals(e.getStatus())).toList());
        Mockito.doAnswer(inv -> { rows.remove(inv.<SosReportAnalysisEntity>getArgument(0).getFilename()); return null; })
                .when(repo).delete(Mockito.any(SosReportAnalysisEntity.class));

        detailRepo = Mockito.mock(SosReportResultDetailRepository.class);
        Mockito.when(detailRepo.findByFilename(Mockito.anyString())).thenAnswer(inv -> Optional.ofNullable(details.get(inv.<String>getArgument(0))));
        Mockito.when(detailRepo.save(Mockito.any(SosReportResultDetailEntity.class))).thenAnswer(inv -> {
            SosReportResultDetailEntity d = inv.getArgument(0);
            details.put(d.getFilename(), d);
            return d;
        });
        Mockito.doAnswer(inv -> { details.remove(inv.<String>getArgument(0)); return null; }).when(detailRepo).deleteByFilename(Mockito.anyString());

        ai = Mockito.mock(AiInsightManager.class);
        llm = Mockito.mock(LlmConfigService.class);
        service = new SosReportAnalyzerService(config, repo, detailRepo, llm, ai);
    }

    @AfterEach
    void tearDown() { service.shutdown(); }

    private static byte[] archive(String messages) throws IOException {
        Map<String, String> o = new LinkedHashMap<>();
        if (messages != null) o.put("var/log/messages", messages);
        return SosFixtures.tarOf(o).xz();
    }

    private SosReportAnalysisEntity upload(String name, byte[] body) throws IOException {
        return service.storeUpload(name, body.length, dest -> Files.write(dest.toPath(), body), "tester");
    }

    private void await(String name) throws Exception {
        for (int i = 0; i < 800 && (service.isAnalyzing(name) || SosReportAnalysisEntity.STATUS_ANALYZING.equals(rows.get(name).getStatus())); i++) {
            Thread.sleep(25);
        }
    }

    private String[] tmpFiles() {
        String[] l = root.resolve("tmp").toFile().list();
        return l == null ? new String[0] : l;
    }

    private void analyzed(String messages) throws Exception {
        upload(NAME, archive(messages));
        service.submitAnalysis(NAME, "tester");
        await(NAME);
        assertEquals(SosReportAnalysisEntity.STATUS_SUCCESS, rows.get(NAME).getStatus(), String.valueOf(rows.get(NAME).getErrorMessage()));
    }

    // ── 업로드 ──────────────────────────────────────────────────

    @Test
    @DisplayName("업로드 — 내용으로 sosreport 인지 본다. 아니면 400 이고 저장소·임시 디렉토리에 남기지 않는다")
    void uploadChecksContent() throws IOException {
        SosReportAnalysisEntity e = upload(NAME, archive(null));
        assertEquals(SosReportAnalysisEntity.STATUS_NOT_ANALYZED, e.getStatus());
        assertEquals("tester", e.getUploadedBy());
        assertTrue(service.fileOf(NAME).isFile());

        // 이름은 sosreport 지만 내용이 아니다
        byte[] plainTar = new SosFixtures.Tar("stuff").file("readme.txt", "hello").xz();
        var ex = assertThrows(SosReportAnalyzerService.UploadRejectedException.class, () -> upload("sosreport-fake.tar.xz", plainTar));
        assertEquals("NOT_SOSREPORT", ex.code());
        assertEquals(400, ex.httpStatus());
        ex = assertThrows(SosReportAnalyzerService.UploadRejectedException.class,
                () -> upload("sosreport-text.tar.xz", "not an archive at all".getBytes(StandardCharsets.UTF_8)));
        assertEquals("NOT_SOSREPORT", ex.code());
        assertFalse(service.fileOf("sosreport-fake.tar.xz").exists());
        assertEquals(0, tmpFiles().length, "받다 만 파일이 남았다");
        assertEquals(1, rows.size());
    }

    @Test
    @DisplayName("업로드 — 같은 이름 409(덮어쓰지 않음), 상한 초과 413, 경로가 든 이름은 마지막 조각만")
    void uploadRejects() throws IOException {
        byte[] body = archive(null);
        upload(NAME, body);
        long before = service.fileOf(NAME).lastModified();
        var dup = assertThrows(SosReportAnalyzerService.UploadRejectedException.class, () -> upload(NAME, archive(OOM_LOG)));
        assertEquals(409, dup.httpStatus());
        assertEquals(body.length, service.fileOf(NAME).length());
        assertEquals(before, service.fileOf(NAME).lastModified());

        var big = assertThrows(SosReportAnalyzerService.UploadRejectedException.class,
                () -> service.storeUpload("big.tar.xz", 5L * 1024 * 1024, dest -> fail("상한을 넘으면 받지도 않는다"), "tester"));
        assertEquals(413, big.httpStatus());

        // 경로가 든 이름은 마지막 조각만 쓴다 — 저장소 밖에 쓰지 않는다
        assertEquals("evil.tar.xz", upload("../evil.tar.xz", body).getFilename());
        assertEquals("b.tar.xz", upload("a/b.tar.xz", body).getFilename());
        assertFalse(Files.exists(root.resolve("evil.tar.xz")));
        assertTrue(Files.exists(root.resolve("dumpfiles/evil.tar.xz")));
        assertThrows(IllegalArgumentException.class, () -> upload("..", body));
        assertThrows(IllegalArgumentException.class, () -> upload("a\nb.tar.xz", body));
    }

    // ── 분석 ────────────────────────────────────────────────────

    @Test
    @DisplayName("분석 — 요약 컬럼·결과·색인을 저장하고, 푼 트리는 남기지 않는다. xsos 가 없어도 성공한다")
    void analyzeStoresResultAndCleansUp() throws Exception {
        analyzed(OOM_LOG);
        SosReportAnalysisEntity e = rows.get(NAME);
        assertEquals("web01", e.getHostname());
        assertEquals("4.18.0-553.el8_10.x86_64", e.getKernel());
        assertEquals("High", e.getSeverity());
        assertTrue(e.getFindingCount() >= 1);
        assertNotNull(e.getCollectedAt());
        assertNotNull(e.getAnalyzedAt());
        assertEquals(0, tmpFiles().length, "해제 디렉토리가 남았다: " + String.join(",", tmpFiles()));

        SosReportResult r = service.loadResult(NAME).orElseThrow();
        assertTrue(r.getFindings().stream().anyMatch(f -> "OOM_KILLER".equals(f.getCode())));
        assertEquals("MISSING", r.getXsos().getStatus());
        assertTrue(service.loadIndexJson(NAME).orElseThrow().contains("var/log/messages"));
        assertEquals(SosReportAnalysisEntity.STATUS_SUCCESS, service.getStatus(NAME).get("status"));
    }

    @Test
    @DisplayName("분석 실패 — 상한 초과·깨진 아카이브·디스크 부족은 코드와 함께 ERROR 로 남고, 푼 트리는 지워진다")
    void failuresAreRecordedAndCleaned() throws Exception {
        upload(NAME, archive(OOM_LOG));
        Mockito.when(config.getSosReportExtractMaxEntries()).thenReturn(3);
        service.submitAnalysis(NAME, "tester");
        await(NAME);
        assertEquals(SosReportAnalysisEntity.STATUS_ERROR, rows.get(NAME).getStatus());
        assertEquals("EXTRACT_LIMIT", rows.get(NAME).getErrorCode());
        assertEquals(0, tmpFiles().length);
        assertTrue(details.isEmpty());

        Mockito.when(config.getSosReportExtractMaxEntries()).thenReturn(10_000);
        Mockito.when(config.getSosReportExtractMinFreeBytes()).thenReturn(Long.MAX_VALUE);
        service.submitAnalysis(NAME, "tester");
        await(NAME);
        assertEquals("NO_SPACE", rows.get(NAME).getErrorCode());
        assertEquals(0, tmpFiles().length);

        // 등록 뒤 원본이 잘린 경우
        Mockito.when(config.getSosReportExtractMinFreeBytes()).thenReturn(1024L);
        byte[] whole = Files.readAllBytes(service.fileOf(NAME).toPath());
        Files.write(service.fileOf(NAME).toPath(), java.util.Arrays.copyOf(whole, whole.length / 2));
        service.submitAnalysis(NAME, "tester");
        await(NAME);
        assertEquals(SosReportAnalysisEntity.STATUS_ERROR, rows.get(NAME).getStatus());
        assertEquals("IO_ERROR", rows.get(NAME).getErrorCode());
        assertEquals(0, tmpFiles().length);
        assertEquals("ERROR", service.getStatus(NAME).get("status"));
        assertEquals("IO_ERROR", service.getStatus(NAME).get("errorCode"));
    }

    @Test
    @DisplayName("기동 복구 — ANALYZING 에 남은 행은 INTERRUPTED 로, tmp 의 해제 디렉토리·받다 만 파일은 지운다")
    void recoversOnStartup() throws Exception {
        upload(NAME, archive(null));
        rows.get(NAME).setStatus(SosReportAnalysisEntity.STATUS_ANALYZING);
        Path tmp = Files.createDirectories(root.resolve("tmp"));
        Files.createDirectories(tmp.resolve("sos-1234/var/log"));
        Files.writeString(tmp.resolve("sos-1234/var/log/messages"), "x");
        Files.writeString(tmp.resolve("abc.part"), "x");
        Files.writeString(tmp.resolve("keep-me.txt"), "x");   // 우리가 만든 것이 아니면 건드리지 않는다
        service.recoverInterrupted();
        assertEquals(SosReportAnalysisEntity.STATUS_ERROR, rows.get(NAME).getStatus());
        assertEquals("INTERRUPTED", rows.get(NAME).getErrorCode());
        assertArrayEquals(new String[]{"keep-me.txt"}, tmpFiles());
    }

    @Test
    @DisplayName("상태 조회 — 작업 없이 ANALYZING 인 행(고아)은 조회 때 바로잡는다")
    void statusFixesOrphan() throws Exception {
        upload(NAME, archive(null));
        rows.get(NAME).setStatus(SosReportAnalysisEntity.STATUS_ANALYZING);
        assertEquals("ERROR", service.getStatus(NAME).get("status"));
        assertEquals("INTERRUPTED", rows.get(NAME).getErrorCode());
        assertEquals("MISSING", service.getStatus("none.tar.xz").get("status"));
    }

    // ── 원문 ────────────────────────────────────────────────────

    @Test
    @DisplayName("원문 — 색인에 있는 파일만 읽는다. 링크는 대상으로 건너가고, 없는 경로·디렉토리·탈출 경로는 거부한다")
    void readFileOnlyFromIndex() throws Exception {
        analyzed(OOM_LOG);
        Map<String, Object> m = service.readFile(NAME, "var/log/messages", 0);
        assertEquals(OOM_LOG, m.get("text"));
        assertEquals(-1L, ((Number) m.get("next")).longValue());

        Map<String, Object> viaLink = service.readFile(NAME, "hostname", 0);
        assertEquals("sos_commands/host/hostname", viaLink.get("path"));
        assertEquals("web01\n", viaLink.get("text"));

        for (String bad : new String[]{"etc/shadow", "../../etc/passwd", "/etc/passwd", "sos_commands", "var/log/../log/messages", ""}) {
            assertThrows(IllegalArgumentException.class, () -> service.readFile(NAME, bad, 0), bad);
        }
        assertThrows(IllegalArgumentException.class, () -> service.readFile(NAME, null, 0));
    }

    @Test
    @DisplayName("원문 — 조각으로 나눠 주고 줄 경계에서 끊는다. 이어 읽으면 원문과 같다. 바이너리는 내용을 주지 않는다")
    void readFileInChunks() throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 400; i++) sb.append("Dec  1 09:00:01 web01 app[1]: 줄 번호 ").append(i).append(" — 한글이 섞인 로그\n");
        Map<String, String> o = new LinkedHashMap<>();
        o.put("var/log/messages", sb.toString());
        SosFixtures.Tar t = SosFixtures.tarOf(o);
        t.file("var/log/wtmp", new byte[]{1, 2, 0, 0, 3, 4, 0});
        upload(NAME, t.xz());
        service.submitAnalysis(NAME, "tester");
        await(NAME);

        StringBuilder got = new StringBuilder();
        long off = 0;
        int chunks = 0;
        while (off >= 0) {
            Map<String, Object> m = service.readFile(NAME, "var/log/messages", off);
            String text = (String) m.get("text");
            long next = ((Number) m.get("next")).longValue();
            if (next > 0) assertTrue(text.endsWith("\n"), "조각은 줄 끝에서 끊는다");
            got.append(text);
            off = next;
            assertTrue(++chunks < 100);
        }
        assertTrue(chunks > 1, "여러 조각이어야 한다");
        assertEquals(sb.toString(), got.toString());

        Map<String, Object> bin = service.readFile(NAME, "var/log/wtmp", 0);
        assertEquals(Boolean.TRUE, bin.get("binary"));
        assertNull(bin.get("text"));
    }

    @Test
    @DisplayName("원문 — 분석 결과나 원본이 없으면 읽지 않는다")
    void readFileNeedsResultAndArchive() throws Exception {
        upload(NAME, archive(OOM_LOG));
        assertEquals("NO_RESULT", assertThrows(SosException.class, () -> service.readFile(NAME, "var/log/messages", 0)).code());
        service.submitAnalysis(NAME, "tester");
        await(NAME);
        assertTrue(service.fileOf(NAME).delete());
        assertEquals("FILE_MISSING", assertThrows(SosException.class, () -> service.readFile(NAME, "var/log/messages", 0)).code());
    }

    @Test
    @DisplayName("찾기 — 글자 그대로·대소문자 무시. 범위(로그/전체)와 건수 상한을 지킨다")
    void searchLiteral() throws Exception {
        StringBuilder sb = new StringBuilder(OOM_LOG);
        for (int i = 0; i < 30; i++) sb.append("Dec  1 10:00:").append(String.format("%02d", i)).append(" web01 app[1]: retry.count=").append(i).append('\n');
        analyzed(sb.toString());

        Map<String, Object> m = service.search(NAME, "OUT OF MEMORY", "logs");
        @SuppressWarnings("unchecked") List<Map<String, Object>> hits = (List<Map<String, Object>>) m.get("hits");
        assertEquals(1, hits.size());
        assertEquals("var/log/messages", hits.get(0).get("path"));
        assertEquals(1, hits.get(0).get("line"));
        assertEquals(Boolean.FALSE, m.get("truncated"));

        // 정규식이 아니다 — '.' 은 글자 그대로
        assertEquals(30, ((List<?>) raise(10_000).search(NAME, "retry.count", "logs").get("hits")).size());
        assertEquals(0, ((List<?>) service.search(NAME, "retryXcount", "logs").get("hits")).size());
        assertEquals(0, ((List<?>) service.search(NAME, ".*", "all").get("hits")).size(), "'.*' 는 그 글자를 찾는다");

        // 범위: 호스트명 파일은 로그가 아니다
        assertEquals(0, ((List<?>) service.search(NAME, "Ootpa", "logs").get("hits")).size());
        assertEquals(1, ((List<?>) service.search(NAME, "Ootpa", "all").get("hits")).size());

        // 건수 상한
        Mockito.when(config.getSosReportSearchMaxHits()).thenReturn(10);
        Map<String, Object> capped = service.search(NAME, "retry.count", "logs");
        assertEquals(10, ((List<?>) capped.get("hits")).size());
        assertEquals(Boolean.TRUE, capped.get("truncated"));

        assertThrows(IllegalArgumentException.class, () -> service.search(NAME, "a", "logs"));
        assertThrows(IllegalArgumentException.class, () -> service.search(NAME, "x".repeat(500), "logs"));
        assertThrows(IllegalArgumentException.class, () -> service.search(NAME, null, "logs"));
    }

    private SosReportAnalyzerService raise(int maxHits) {
        Mockito.when(config.getSosReportSearchMaxHits()).thenReturn(maxHits);
        return service;
    }

    // ── 삭제 ────────────────────────────────────────────────────

    @Test
    @DisplayName("삭제 — 원본을 못 지우면 기록·결과를 남기고 던진다(S6-005)")
    void deleteFailureKeepsRecord() throws Exception {
        analyzed(OOM_LOG);
        SosReportAnalyzerService stuck = withUndeletable(NAME);
        assertThrows(com.heapdump.analyzer.util.UserFacingException.class, () -> stuck.delete(NAME, true, "tester"));
        assertEquals(SosReportAnalysisEntity.STATUS_SUCCESS, rows.get(NAME).getStatus());
        assertFalse(details.isEmpty());
    }

    /** 지워지지 않는 파일 — {@code toPath()} 가 비어 있지 않은 디렉토리를 가리킨다(root 로 도는 시험에서는 권한으로 막을 수 없다). */
    private SosReportAnalyzerService withUndeletable(String name) throws Exception {
        java.nio.file.Path stuck = Files.createDirectories(root.resolve("stuck"));
        Files.writeString(stuck.resolve("x"), "x");
        java.io.File f = new java.io.File(service.fileOf(name).getPath()) {
            @Override public java.nio.file.Path toPath() { return stuck; }
        };
        SosReportAnalyzerService spy = Mockito.spy(service);
        Mockito.doReturn(f).when(spy).fileOf(name);
        return spy;
    }

    @Test
    @DisplayName("삭제 — 결과·색인·AI 해석을 함께 지운다. 파일을 남기면 미분석으로 돌아가고 옛 요약은 지운다")
    void deleteRemovesEverything() throws Exception {
        analyzed(OOM_LOG);
        service.delete(NAME, false, "tester");
        // 분석이 끝날 때 한 번(옛 해석 폐기), 삭제할 때 한 번
        Mockito.verify(ai, Mockito.times(2)).deleteAiInsight(SosReportAnalyzerService.insightKey(NAME));
        assertTrue(details.isEmpty());
        SosReportAnalysisEntity e = rows.get(NAME);
        assertEquals(SosReportAnalysisEntity.STATUS_NOT_ANALYZED, e.getStatus());
        assertNull(e.getHostname());
        assertNull(e.getSeverity());
        assertNull(e.getFindingCount());
        assertTrue(service.fileOf(NAME).isFile());
        assertTrue(service.loadResult(NAME).isEmpty(), "캐시에도 남지 않는다");
        assertEquals("NO_RESULT", assertThrows(SosException.class, () -> service.readFile(NAME, "var/log/messages", 0)).code());

        service.delete(NAME, true, "tester");
        assertFalse(service.fileOf(NAME).exists());
        assertTrue(rows.isEmpty());
    }

    @Test
    @DisplayName("목록 동기화 — 디스크에 놓인 파일은 등록하고, 사라진 파일은 표시하며, 다른 파일로 바뀌어 돌아오면 옛 결과를 버린다")
    void syncWithDisk() throws Exception {
        analyzed(OOM_LOG);
        Files.write(root.resolve("dumpfiles/sosreport-db07-x.tar.xz"), archive(null));
        List<SosReportAnalysisEntity> list = service.syncWithDisk();
        assertEquals(2, list.size());

        assertTrue(service.fileOf(NAME).delete());
        service.syncWithDisk();
        assertTrue(rows.get(NAME).isFileDeleted());
        assertEquals(SosReportAnalysisEntity.STATUS_SUCCESS, rows.get(NAME).getStatus(), "결과는 남는다");

        Files.write(service.fileOf(NAME).toPath(), archive(null));   // 크기가 다른 새 파일
        service.syncWithDisk();
        assertFalse(rows.get(NAME).isFileDeleted());
        assertEquals(SosReportAnalysisEntity.STATUS_NOT_ANALYZED, rows.get(NAME).getStatus());
        assertNull(rows.get(NAME).getSeverity());
        assertTrue(details.isEmpty());
    }

    // ── AI ──────────────────────────────────────────────────────

    @Test
    @DisplayName("AI — 프롬프트에는 별칭만 나가고, 받은 답은 원래 이름으로 되돌린다")
    void aiMasksAndUnmasks() throws Exception {
        analyzed(OOM_LOG);
        Mockito.when(llm.callLlmAnalysis(Mockito.anyString(), Mockito.anyString())).thenAnswer(inv -> {
            String prompt = inv.getArgument(0);
            java.util.regex.Matcher h = java.util.regex.Pattern.compile("HOST_\\d+").matcher(prompt);
            assertTrue(h.find(), "호스트 별칭이 프롬프트에 있어야 한다");
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("severity", "high");
            data.put("summary", h.group() + " 에서 OOM 이 발생했습니다.");
            data.put("recommendations", new ArrayList<>(List.of("힙 크기 확인")));
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("success", true);
            res.put("data", data);
            res.put("model", "test-model");
            return res;
        });
        Map<String, Object> res = service.analyzeWithAi(NAME);
        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        Mockito.verify(llm).callLlmAnalysis(prompt.capture(), Mockito.eq(SosReportPromptBuilder.SYSTEM_PROMPT));
        for (String secret : List.of("web01", "example.com", "192.0.2.77", "192.0.2.10", "appuser", NAME)) {
            assertFalse(prompt.getValue().contains(secret), secret + " 가 프롬프트에 남았다");
        }
        @SuppressWarnings("unchecked") Map<String, Object> data = (Map<String, Object>) res.get("data");
        assertEquals("High", data.get("severity"), "심각도 표기를 정규화한다");
        assertTrue(String.valueOf(data.get("summary")).startsWith("web01"), "답에서는 원래 이름으로: " + data.get("summary"));
    }

    @Test
    @DisplayName("AI — 분석 결과가 없으면 LLM 을 부르지 않는다")
    void aiNeedsResult() throws Exception {
        upload(NAME, archive(null));
        Map<String, Object> res = service.analyzeWithAi(NAME);
        assertEquals(Boolean.FALSE, res.get("success"));
        assertEquals("NO_RESULT", res.get("errorCode"));
        Mockito.verifyNoInteractions(llm);
    }

    @Test
    @DisplayName("분류 편입 — 확인된 sosreport 만 옮겨 등록하고, 거부되면 원래 자리에 그대로 둔다. 파일 없이 남은 옛 기록은 이어받지 않는다")
    void adoptFile() throws Exception {
        Path src = Files.createDirectories(root.resolve("heap"));
        SosReportAnalysisEntity old = new SosReportAnalysisEntity();
        old.setFilename(NAME);
        old.setStatus(SosReportAnalysisEntity.STATUS_SUCCESS);
        old.setFileDeleted(true);
        old.setHostname("old-host");
        repo.save(old);
        Path good = Files.write(src.resolve(NAME), archive(OOM_LOG));
        SosReportAnalysisEntity e = service.adoptFile(good.toFile(), "tester", "web-01");
        assertFalse(Files.exists(good), "원본이 남았다");
        assertTrue(service.fileOf(NAME).isFile());
        assertEquals(SosReportAnalysisEntity.STATUS_NOT_ANALYZED, e.getStatus());
        assertEquals("web-01", e.getSourceServer());
        assertNull(e.getHostname(), "옛 파일의 결과가 새 파일에 붙었다");
        assertFalse(e.isFileDeleted());

        Path dup = Files.write(src.resolve(NAME), archive(null));
        assertThrows(IllegalStateException.class, () -> service.adoptFile(dup.toFile(), "tester", null));
        assertTrue(Files.exists(dup));

        Path bad = Files.writeString(src.resolve("notes.tar.xz"), "not an archive");
        assertThrows(IllegalArgumentException.class, () -> service.adoptFile(bad.toFile(), "tester", null));
        assertTrue(Files.exists(bad) && !rows.containsKey("notes.tar.xz"));

        Path big = Files.write(src.resolve("big.tar.xz"), new byte[4 * 1024 * 1024 + 1]);
        assertThrows(IllegalArgumentException.class, () -> service.adoptFile(big.toFile(), "tester", null));
        assertTrue(Files.exists(big));
    }
}
