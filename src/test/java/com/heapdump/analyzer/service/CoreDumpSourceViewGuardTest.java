package com.heapdump.analyzer.service;

import tools.jackson.databind.ObjectMapper;
import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.model.CoreDumpAnalysisResult;
import com.heapdump.analyzer.model.GdbStackFrame;
import com.heapdump.analyzer.model.GdbThreadInfo;
import com.heapdump.analyzer.repository.CoreDumpAnalysisRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 코어 덤프 소스 보기 경로 가드 (보안 조사 S1-007, 2026-12-11).
 *
 * <p>종전엔 {@code GET /api/core-dump/{f}/source?location=/etc/shadow:1&context=99999} 로 서버의 아무 파일이나
 * 앱 권한(root)으로 읽을 수 있었다. 지금은 ① 분석 결과의 프레임 위치 ② 절대경로 ③ 소스 확장자(요청·실제 경로)
 * ④ 금지 디렉토리 밖 ⑤ 일반 파일·크기 상한, 그리고 context 상한을 건다. 실제 파일·심볼릭 링크로 확인한다.
 */
class CoreDumpSourceViewGuardTest {

    private static final String CORE = "crash_demo_src.core";

    @TempDir Path tmp;
    private CoreDumpAnalyzerService service;
    private HeapDumpConfig config;
    private Path srcDir;

    @BeforeEach
    void setUp() throws Exception {
        Path coreRoot = Files.createDirectories(tmp.resolve("coredump"));
        srcDir = Files.createDirectories(tmp.resolve("src"));
        config = mock(HeapDumpConfig.class);
        when(config.getCoreDumpDirectory()).thenReturn(coreRoot.toString());
        // S3-004: 소스 보기는 허용 루트 아래만 — 이 테스트의 소스 디렉토리를 루트로 준다
        when(config.getCoreDumpSourceAllowedRoots()).thenReturn(List.of(srcDir.toString()));
        service = new CoreDumpAnalyzerService(config, mock(CoreDumpAnalysisRepository.class), new ObjectMapper(),
                mock(HeapDumpAnalyzerService.class), mock(LlmConfigService.class), mock(AiInsightManager.class),
                mock(CoreDumpSysrootService.class));
    }

    private static GdbStackFrame frame(String location) {
        GdbStackFrame f = new GdbStackFrame();
        f.setLocation(location);
        return f;
    }

    /** 현재 result.json 에 메인 백트레이스 + 스레드 1개로 프레임 위치를 심는다. */
    private void seed(List<String> mainLocations, List<String> threadLocations) throws Exception {
        CoreDumpAnalysisResult r = new CoreDumpAnalysisResult();
        r.setFilename(CORE);
        List<GdbStackFrame> main = new ArrayList<>();
        for (String l : mainLocations) main.add(frame(l));
        r.setMainBacktrace(main);
        GdbThreadInfo t = new GdbThreadInfo();
        List<GdbStackFrame> tb = new ArrayList<>();
        for (String l : threadLocations) tb.add(frame(l));
        t.setBacktrace(tb);
        r.setAllThreads(List.of(t));
        File dir = service.dataDir(CORE);
        assertTrue(dir.mkdirs() || dir.isDirectory());
        new ObjectMapper().writeValue(service.resultJsonFile(CORE), r);
    }

    private Path writeLines(String name, int n) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= n; i++) sb.append("line ").append(i).append('\n');
        return Files.writeString(srcDir.resolve(name), sb.toString(), StandardCharsets.UTF_8);
    }

    private Map<String, Object> read(String location, int context) {
        return service.readSourceContext(CORE, location, context, "tester");
    }

    @Test
    @DisplayName("정상: 분석 결과에 나온 .c 위치는 열리고, context 는 상한(30)으로 잘린다")
    void legitimateFrameSourceOpens() throws Exception {
        Path c = writeLines("crash.c", 100);
        String loc = c + ":50";
        seed(List.of(loc), List.of());
        Map<String, Object> r = read(loc, 99999);
        assertNull(r.get("error"), String.valueOf(r.get("error")));
        assertEquals(50 - CoreDumpAnalyzerService.SOURCE_CONTEXT_MAX, r.get("startLine"));
        assertEquals(2 * CoreDumpAnalyzerService.SOURCE_CONTEXT_MAX + 1, ((List<?>) r.get("lines")).size());
        // 화면이 쓰는 context=8 은 그대로
        assertEquals(17, ((List<?>) read(loc, 8).get("lines")).size());
    }

    @Test
    @DisplayName("스레드 백트레이스의 위치와 리비전 결과의 위치도 허용된다")
    void threadAndRevisionLocationsAllowed() throws Exception {
        Path h = writeLines("worker.h", 10);
        seed(List.of(), List.of(h + ":3"));
        assertNull(read(h + ":3", 2).get("error"));

        // 현재 결과를 리비전으로 넘기고 새 결과에는 다른 위치만 둔다 — 리비전 화면에서 본 위치도 열려야 한다
        assertNotNull(service.archiveCurrentResult(CORE));
        Path c = writeLines("other.c", 5);
        seed(List.of(c + ":1"), List.of());
        assertNull(read(h + ":3", 2).get("error"), "리비전 결과의 프레임 위치");
        assertNull(read(c + ":1", 2).get("error"), "현재 결과의 프레임 위치");
    }

    @Test
    @DisplayName("공격: 분석 결과에 없는 위치(/etc/shadow 등)는 열지 않는다")
    void nonFrameLocationRejected() throws Exception {
        Path c = writeLines("crash.c", 10);
        seed(List.of(c + ":5"), List.of());
        for (String loc : new String[]{"/etc/shadow:1", "/etc/passwd:1", "/root/.ssh/id_rsa:1", c + ":6", c + "x:5"}) {
            Object err = read(loc, 99999).get("error");
            assertNotNull(err, "열리면 안 됨: " + loc);
            assertTrue(String.valueOf(err).contains("분석 결과에 없는 위치"), loc + " → " + err);
        }
    }

    @Test
    @DisplayName("공격: 업로드한 코어의 디버그 정보가 프레임 위치를 정해도 소스 확장자가 아니면 열지 않는다")
    void frameLocationWithNonSourceExtensionRejected() throws Exception {
        Path secret = Files.writeString(srcDir.resolve("secret.txt"), "top secret\n", StandardCharsets.UTF_8);
        Path props = Files.writeString(srcDir.resolve("application.properties"), "spring.datasource.password=x\n");
        Path java = Files.writeString(srcDir.resolve("HeapDumpConfig.java"), "class X {}\n");
        seed(List.of(secret + ":1", props + ":1", java + ":1", "/etc/passwd:1", "/etc/shadow:1"), List.of());
        for (String loc : new String[]{secret + ":1", props + ":1", java + ":1", "/etc/passwd:1", "/etc/shadow:1"}) {
            Object err = read(loc, 5).get("error");
            assertNotNull(err, "열리면 안 됨: " + loc);
            assertFalse(read(loc, 5).containsKey("lines"), loc);
        }
    }

    @Test
    @DisplayName("공격: .c 이름의 심볼릭 링크가 다른 파일을 가리키면 실제 경로 확장자로 거부")
    void symlinkToNonSourceRejected() throws Exception {
        Path secret = Files.writeString(srcDir.resolve("secret.txt"), "top secret\n", StandardCharsets.UTF_8);
        Path link1 = Files.createSymbolicLink(srcDir.resolve("evil.c"), secret);
        Path link2 = Files.createSymbolicLink(srcDir.resolve("passwd.c"), Paths.get("/etc/passwd"));
        seed(List.of(link1 + ":1", link2 + ":1"), List.of());
        for (Path l : new Path[]{link1, link2}) {
            Map<String, Object> r = read(l + ":1", 5);
            assertNotNull(r.get("error"), "링크로 열리면 안 됨: " + l);
            assertFalse(r.containsKey("lines"));
        }
    }

    @Test
    @DisplayName("상대경로 위치는 앱 작업 디렉토리 기준으로 풀지 않는다")
    void relativeLocationNotResolvedAgainstAppDir() throws Exception {
        seed(List.of("../sysdeps/unix/sysv/linux/raise.c:50", "src/main/resources/application.properties:1",
                "pom.xml:1"), List.of());
        for (String loc : new String[]{"../sysdeps/unix/sysv/linux/raise.c:50", "src/main/resources/application.properties:1", "pom.xml:1"}) {
            Map<String, Object> r = read(loc, 5);
            assertNotNull(r.get("error"), loc);
            assertFalse(r.containsKey("lines"), loc);
        }
    }

    @Test
    @DisplayName("크기 상한을 넘는 소스 파일은 읽지 않는다")
    void oversizeSourceRejected() throws Exception {
        Path big = srcDir.resolve("huge.c");
        byte[] chunk = new byte[1024 * 1024];
        java.util.Arrays.fill(chunk, (byte) 'a');
        try (var out = Files.newOutputStream(big)) {
            for (int i = 0; i <= CoreDumpAnalyzerService.SOURCE_FILE_MAX_BYTES / chunk.length; i++) out.write(chunk);
        }
        seed(List.of(big + ":1"), List.of());
        assertTrue(String.valueOf(read(big + ":1", 5).get("error")).contains("너무 큽니다"));
    }

    // ── S3-004: 허용 루트 ─────────────────────────────────────────

    @Test
    @DisplayName("S3-004 공격: #line 으로 프레임 위치를 허용 루트 밖 .c 파일로 정해도 열지 않는다")
    void lineDirectiveOutsideAllowedRootRejected() throws Exception {
        // 업로드한 실행 파일의 #line 2 "<다른 사용자 디렉토리>/notes.c" 가 gdb 프레임 위치가 된 상황
        Path other = Files.createDirectories(tmp.resolve("home/victim"));
        Path victim = Files.writeString(other.resolve("notes.c"), "int secret = 42;\n", StandardCharsets.UTF_8);
        seed(List.of(victim + ":1"), List.of());
        Map<String, Object> r = read(victim + ":1", 30);
        assertFalse(r.containsKey("lines"), "허용 루트 밖은 열리면 안 된다");
        assertTrue(String.valueOf(r.get("error")).contains("허용 디렉토리"), String.valueOf(r.get("error")));
    }

    @Test
    @DisplayName("S3-004 공격: 허용 루트 안의 .c 링크가 루트 밖 .c 를 가리키면 실제 경로로 거부")
    void symlinkEscapingAllowedRootRejected() throws Exception {
        Path other = Files.createDirectories(tmp.resolve("elsewhere"));
        Path target = Files.writeString(other.resolve("real.c"), "x\n", StandardCharsets.UTF_8);
        Path link = Files.createSymbolicLink(srcDir.resolve("inside.c"), target);
        seed(List.of(link + ":1"), List.of());
        Map<String, Object> r = read(link + ":1", 5);
        assertFalse(r.containsKey("lines"));
        assertTrue(String.valueOf(r.get("error")).contains("허용 디렉토리"), String.valueOf(r.get("error")));
    }

    @Test
    @DisplayName("S3-004: 허용 루트가 비어 있으면 소스 보기가 모두 거부된다")
    void emptyAllowedRootsDenyAll() throws Exception {
        Path c = writeLines("crash.c", 10);
        seed(List.of(c + ":5"), List.of());
        when(config.getCoreDumpSourceAllowedRoots()).thenReturn(List.of());
        assertFalse(read(c + ":5", 2).containsKey("lines"));
    }

    @Test
    @DisplayName("S3-004: 허용 루트 판정 — 경로 구성요소 단위, 없는·상대 루트는 무시, 링크 루트는 실제 경로로")
    void allowedRootPredicate() throws Exception {
        Path a = Files.createDirectories(tmp.resolve("roots/src"));
        Path ax = Files.createDirectories(tmp.resolve("roots/srcx"));
        Path f = Files.writeString(a.resolve("a.c"), "x\n");
        Path fx = Files.writeString(ax.resolve("b.c"), "x\n");
        List<String> roots = List.of(a.toString());
        assertTrue(CoreDumpAnalyzerService.isUnderAllowedRoot(f.toRealPath(), roots));
        assertFalse(CoreDumpAnalyzerService.isUnderAllowedRoot(fx.toRealPath(), roots), "/…/srcx 는 /…/src 아래가 아니다");
        assertFalse(CoreDumpAnalyzerService.isUnderAllowedRoot(f.toRealPath(), List.of("roots/src", tmp + "/nope")));
        assertFalse(CoreDumpAnalyzerService.isUnderAllowedRoot(f.toRealPath(), null));
        Path linkRoot = Files.createSymbolicLink(tmp.resolve("linkroot"), a);
        assertTrue(CoreDumpAnalyzerService.isUnderAllowedRoot(f.toRealPath(), List.of(linkRoot.toString())), "링크 루트");
    }

    @Test
    @DisplayName("S3-004: 설정 파싱 — 쉼표 구분·공백 제거·절대경로만, 기본값은 시스템 소스 디렉토리")
    void allowedRootsParsing() throws Exception {
        assertEquals(List.of("/usr/src", "/srv/build"), HeapDumpConfig.parseSourceRoots(" /usr/src , relative, ,/srv/build "));
        assertEquals(List.of(), HeapDumpConfig.parseSourceRoots(""));
        assertEquals(List.of(), HeapDumpConfig.parseSourceRoots(null));
        assertTrue(HeapDumpConfig.parseSourceRoots(HeapDumpConfig.DEFAULT_CORE_SOURCE_ROOTS).contains("/usr/src"));
        String props = Files.readString(Path.of("src/main/resources/application.properties"));
        assertTrue(props.lines().anyMatch(l -> l.startsWith("coredump.source.allowed-roots=")), "기본값 줄이 있어야 운영자가 찾는다");
    }

    @Test
    @DisplayName("확장자·금지 디렉토리 판정 단위 검사")
    void helperPredicates() {
        assertTrue(CoreDumpAnalyzerService.hasSourceExtension("/usr/src/debug/glibc/raise.c"));
        assertTrue(CoreDumpAnalyzerService.hasSourceExtension("/x/start.S"), "대문자 .S(어셈블리)");
        assertTrue(CoreDumpAnalyzerService.hasSourceExtension("/x/os_linux.cpp"));
        assertFalse(CoreDumpAnalyzerService.hasSourceExtension("/etc/shadow"));
        assertFalse(CoreDumpAnalyzerService.hasSourceExtension("/root/.ssh/id_rsa"));
        assertFalse(CoreDumpAnalyzerService.hasSourceExtension("/x/.c"), "확장자만 있는 숨김 파일");
        assertFalse(CoreDumpAnalyzerService.hasSourceExtension("/x/App.java"));
        assertFalse(CoreDumpAnalyzerService.hasSourceExtension("/x/settings.json"));

        assertTrue(CoreDumpAnalyzerService.isUnderDeniedRoot(Paths.get("/etc/foo.c")));
        assertTrue(CoreDumpAnalyzerService.isUnderDeniedRoot(Paths.get("/proc/self/environ.c")));
        assertTrue(CoreDumpAnalyzerService.isUnderDeniedRoot(Paths.get("/root/build/a.c")));
        assertTrue(CoreDumpAnalyzerService.isUnderDeniedRoot(Paths.get(System.getProperty("user.dir"), "src", "x.c")),
                "앱 작업 디렉토리");
        assertFalse(CoreDumpAnalyzerService.isUnderDeniedRoot(Paths.get("/etcetera/a.c")), "경로 구성요소 단위 비교");
        assertFalse(CoreDumpAnalyzerService.isUnderDeniedRoot(Paths.get("/usr/src/debug/glibc/raise.c")));
    }
}
