package com.heapdump.analyzer.service;

import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.model.CoreDumpAnalysisResult;
import com.heapdump.analyzer.repository.CoreDumpAnalysisRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** gdb 출력 상한 (보안 조치 S7-006, BACKEND_NOTES.md 함정 161). */
class GdbOutputLimitTest {

    private static final String P = "===SECTION:";

    private static ByteArrayInputStream in(String s) { return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8)); }

    private static CoreDumpAnalyzerService service() {
        HeapDumpConfig config = mock(HeapDumpConfig.class);
        when(config.getGdbCliPath()).thenReturn("gdb");
        return new CoreDumpAnalyzerService(config, mock(CoreDumpAnalysisRepository.class), new ObjectMapper(),
                mock(HeapDumpAnalyzerService.class), mock(LlmConfigService.class), mock(AiInsightManager.class), mock(CoreDumpSysrootService.class));
    }

    @Test
    @DisplayName("상한 안의 출력은 글자 그대로이고, 화면에는 여러 줄을 묶어 빠짐없이 보낸다")
    void smallOutputUnchanged() throws Exception {
        StringBuilder sb = new StringBuilder("GNU gdb\n" + P + "bt===\n");
        for (int i = 0; i < 2000; i++) sb.append("#").append(i).append("  0x1 in 함수 () at a.c:1\n");
        GdbOutputCollector c = new GdbOutputCollector(P);
        List<String> batches = new ArrayList<>();
        c.collect(in(sb.toString()), batches::add);
        assertEquals(sb.toString(), c.text());
        assertEquals(sb.toString(), String.join("\n", batches) + "\n");
        assertTrue(batches.size() < 50, "줄마다 보내지 않는다: " + batches.size());
        assertTrue(c.cutSections().isEmpty() && !c.totalLimitHit());

        GdbOutputCollector noEol = new GdbOutputCollector(P);
        noEol.collect(in("a\r\n\nlast"), x -> { });
        assertEquals("a\n\nlast\n", noEol.text());
    }

    @Test
    @DisplayName("한 섹션이 넘치면 그 섹션만 자르고 뒤 섹션은 남긴다")
    void cutsOnlyTheLongSection() throws Exception {
        GdbOutputCollector c = new GdbOutputCollector(P, 1000, 5000, 100);
        List<String> batches = new ArrayList<>();
        c.collect(in(P + "bt_full===\n" + "local = 1\n".repeat(10_000) + P + "disasm===\n=> 0x1: ret\n"), batches::add);
        assertEquals(Set.of("bt_full"), c.cutSections());
        assertFalse(c.totalLimitHit());
        assertTrue(c.text().endsWith(P + "disasm===\n=> 0x1: ret\n"));
        assertTrue(c.length() < 1200, "" + c.length());
        assertEquals(1, c.text().split("생략했습니다", -1).length - 1);
    }

    @Test
    @DisplayName("전체 상한에 닿으면 읽기를 멈추고, 개행 없는 출력도 쌓이지 않는다")
    void stopsAtTotalLimit() throws Exception {
        ByteArrayInputStream src = in((P + "s===\n" + "x".repeat(90) + "\n" + "y".repeat(90) + "\n").repeat(20_000));
        GdbOutputCollector c = new GdbOutputCollector(P, 1000, 5000, 100);
        c.collect(src, x -> { });
        assertTrue(c.totalLimitHit() && c.length() < 5100);
        assertTrue(src.available() > 1_000_000, "끝까지 읽지 않는다");

        GdbOutputCollector one = new GdbOutputCollector(P, 1000, 5000, 100);
        one.collect(in("z".repeat(3_000_000)), x -> { });
        assertTrue(one.length() < 150 && one.text().contains("줄 생략"));
    }

    @Test
    @DisplayName("상한까지 찬 출력(8MB)을 파싱해도 결과가 나오고 경고가 붙는다")
    void parsesFullSizeOutput() throws Exception {
        StringBuilder sb = new StringBuilder(P + "bt===\n");
        for (int i = 0; i < 1000; i++) sb.append("#").append(i).append("  0x0000000000400596 in f (n=1) at r.c:2\n");
        sb.append(P).append("thread_apply===\n");
        for (int t = 1; t <= 200; t++) {
            sb.append("Thread ").append(t).append(" (LWP 1):\n");
            for (int i = 0; i < 500; i++) sb.append("#").append(i).append("  0x0000000000400596 in f (n=1) at r.c:2\n        b = \"1234\"\n");
        }
        sb.append(P).append("disasm===\n=> 0x400596 <f>: ret\n");
        GdbOutputCollector c = new GdbOutputCollector(P);
        c.collect(in(sb.toString()), x -> { });
        CoreDumpAnalysisResult r = service().parseGdbOutput(c.text(), "x.core", "r");
        CoreDumpAnalyzerService.appendOutputLimitWarnings(r, c);
        assertEquals(1000, r.getMainBacktrace().size());
        assertEquals(1, r.getCrashDisassembly().size());
        assertTrue(r.getQualityWarnings().get(0).contains("1,000프레임"), r.getQualityWarnings().toString());
        assertTrue(r.getQualityWarnings().get(1).contains("thread_apply"), r.getQualityWarnings().toString());
    }

    @Test
    @DisplayName("상한에 걸리지 않은 결과에는 경고를 더하지 않는다")
    void noWarningWhenComplete() {
        CoreDumpAnalysisResult r = new CoreDumpAnalysisResult();
        CoreDumpAnalyzerService.appendOutputLimitWarnings(r, new GdbOutputCollector(P));
        assertNull(r.getQualityWarnings());
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    @DisplayName("실제 gdb — 끝없는 재귀로 죽은 코어도 몇 초 안에 끝나고 스택·디스어셈블리가 모두 나온다")
    void realRecursiveCore(@TempDir Path dir) throws Exception {
        assumeTrue(has("gcc") && has("gdb"), "gcc·gdb 필요");
        Files.writeString(dir.resolve("r.c"), "#include <string.h>\nint f(int n,char*p){char b[16];memset(b,n&127,16);return f(n+1,b)+b[3];}\n"
                + "int main(){char c[4];return f(0,c);}\n");
        run(dir, 30, "gcc", "-g", "-O0", "-o", "r", "r.c");
        run(dir, 60, "gdb", "--batch", "--nx", "-ex", "run", "-ex", "generate-core-file r.core", "./r");
        assumeTrue(Files.exists(dir.resolve("r.core")), "이 환경에서는 코어를 만들 수 없다(ptrace 제한)");
        File core = dir.resolve("r.core").toFile(), exec = dir.resolve("r").toFile();

        CoreDumpAnalyzerService svc = service();
        Process p = new ProcessBuilder(svc.buildGdbCommand(core, exec, null, null)).redirectErrorStream(true).start();
        GdbOutputCollector c = new GdbOutputCollector(P);
        Thread t = new Thread(() -> { try { c.collect(p.getInputStream(), x -> { }); } catch (IOException e) { throw new java.io.UncheckedIOException(e); } });
        t.start();
        try {
            assertTrue(p.waitFor(30, TimeUnit.SECONDS), "gdb 가 끝나지 않았다");
        } finally {
            p.destroyForcibly();
        }
        t.join(5000);
        CoreDumpAnalysisResult r = svc.parseGdbOutput(c.text(), "r.core", "r");
        CoreDumpAnalyzerService.appendOutputLimitWarnings(r, c);
        assertEquals(CoreDumpAnalyzerService.GDB_BACKTRACE_LIMIT, r.getMainBacktrace().size());
        assertEquals("SIGSEGV", r.getCrashSignal());
        assertFalse(r.getCrashDisassembly().isEmpty());
        assertTrue(r.getQualityWarnings().get(0).contains("재귀"), r.getQualityWarnings().toString());
    }

    private static boolean has(String cmd) {
        for (String d : System.getenv().getOrDefault("PATH", "").split(File.pathSeparator)) if (new File(d, cmd).canExecute()) return true;
        return false;
    }

    private static void run(Path dir, int sec, String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        if (!p.waitFor(sec, TimeUnit.SECONDS)) { p.destroyForcibly(); fail(String.join(" ", cmd)); }
    }
}
