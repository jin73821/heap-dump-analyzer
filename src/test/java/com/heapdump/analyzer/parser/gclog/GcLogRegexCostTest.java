package com.heapdump.analyzer.parser.gclog;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 조작한 한 줄이 GC 로그 분석을 멈추지 못하게 한다(보안 조치 S7-003, GC_LOG.md 함정 157).
 *
 * <p>고치기 전 정규식은 공백 4천 자짜리 한 줄에 110초 넘게 걸렸다. 정규식을 선형으로 바꾸면서 <b>매칭 결과가 달라지면
 * 안 되므로</b> 옛 정규식을 여기 남겨 무작위 입력으로 대조한다.
 */
class GcLogRegexCostTest {

    private static final String OLD_P = "(?:[^()]|\\([^()]*\\))*";
    private static final Pattern OLD_EVENT_MSG = Pattern.compile(
            "^(Pause [A-Za-z][A-Za-z ]*?|Concurrent [A-Za-z][A-Za-z ]*?|Garbage Collection|Major Collection|Minor Collection)"
                    + "((?: \\(" + OLD_P + "\\))*)"
                    + "(?:\\s+(\\d+(?:\\.\\d+)?)([KMGTB])(?:\\(\\d+%\\))?->(\\d+(?:\\.\\d+)?)([KMGTB])(?:\\((\\d+(?:\\.\\d+)?)([KMGTB])\\))?(?:\\(\\d+%\\))?)?"
                    + "\\s*(?:(\\d+(?:\\.\\d+)?)ms)?\\s*$");
    private static final Pattern OLD_PAREN = Pattern.compile("\\((" + OLD_P + ")\\)");
    private static final Pattern OLD_G1_PAUSE = Pattern.compile("^\\[GC pause(?: \\((" + OLD_P + ")\\))?((?: \\(" + OLD_P + "\\))*)");
    private static final Pattern OLD_FULL = Pattern.compile("^\\[Full GC(?: \\((" + OLD_P + ")\\))?");
    private static final Pattern OLD_GC = Pattern.compile("^\\[GC(?:--)?(?: \\((" + OLD_P + ")\\))?");
    private static final Pattern OLD_TRIPLE = Pattern.compile(
            "(\\d+(?:\\.\\d+)?)([KMGTB]?)(?:\\((\\d+(?:\\.\\d+)?)([KMGTB]?)\\))?->(\\d+(?:\\.\\d+)?)([KMGTB]?)\\((\\d+(?:\\.\\d+)?)([KMGTB]?)\\)");
    private static final Pattern OLD_NESTED = Pattern.compile(
            "(?:(\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}[+-]\\d{4}): )?(?:(\\d+\\.\\d+): )?"
                    + "\\[CMS-concurrent-([\\w-]+?)(?:: (\\d+(?:\\.\\d+)?)/(\\d+(?:\\.\\d+)?) secs)?\\](?: ?\\[Times: [^\\]]*\\])?");

    // ── 결과 동일 ───────────────────────────────────────────────

    @Test
    @DisplayName("통합 로깅 이벤트 정규식은 고치기 전과 같은 결과를 낸다")
    void eventMessageMatchesLikeBefore() throws Exception {
        String[] head = {"Pause Young", "Pause Full", "Pause", "Pause A", "Concurrent Mark Cycle", "Concurrent",
                "Garbage Collection", "Major Collection", "Minor Collection", "Pause  Young"};
        String[] tok = {" ", " ", "  ", "\t", " (Normal)", " (G1 Evacuation Pause)", " (System.gc())", "(x)", " (", ")", "(",
                " 14M->2M(258M)", " 14M(50%)->2M(25%)", "1.5G->2G", " 3.363ms", "3ms", "7", ".", "M", "->", "%", "a", "Mark"};
        compare(OLD_EVENT_MSG, current(UnifiedGcLogParser.class, "EVENT_MSG"), head, tok, 7, 300_000, true);
        // 낱말 사이 공백·괄호 앞 남는 공백
        for (String s : new String[]{"Pause Young   (Normal) 3ms", "Pause Young (Normal)  (Mixed) 3ms", "Pause  A 3ms",
                "Garbage Collection  (Proactive) 10M(1%)->5M(1%)", "Pause A   ", "Pause Young  14M->2M(258M)  3ms "}) {
            assertSame(OLD_EVENT_MSG, current(UnifiedGcLogParser.class, "EVENT_MSG"), s, true);
        }
    }

    @Test
    @DisplayName("JDK 8 정규식은 고치기 전과 같은 결과를 낸다")
    void jdk8PatternsMatchLikeBefore() throws Exception {
        String[] parenHead = {"[GC pause", "[Full GC", "[GC", "[GC--", ""};
        String[] parenTok = {" (", "(", ")", " (young)", " (System.gc())", " (a(b)c)", " ", "x", "()", "[", "1.0 secs]"};
        compare(OLD_G1_PAUSE, current(Jdk8GcLogParser.class, "G1_PAUSE"), parenHead, parenTok, 8, 100_000, false);
        compare(OLD_FULL, current(Jdk8GcLogParser.class, "FULL"), parenHead, parenTok, 8, 100_000, false);
        compare(OLD_GC, current(Jdk8GcLogParser.class, "GC"), parenHead, parenTok, 8, 100_000, false);
        compare(OLD_PAREN, current(Jdk8GcLogParser.class, "PAREN"), parenHead, parenTok, 8, 100_000, false);

        String[] sizeTok = {"1", "23", ".", "4.5", "K", "M", "(", ")", "->", "33280K->5100K(38400K)",
                "24.0M(24.0M)->10.2M(256.0M)", ": ", " ", "x"};
        compare(OLD_TRIPLE, current(Jdk8GcLogParser.class, "TRIPLE"), new String[]{""}, sizeTok, 12, 200_000, false);

        String[] cmsTok = {"2026-09-14T00:52:33.485+0900: ", "12.3: ", "1", ".", ": ", "9", "[CMS-concurrent-mark: 1.6/1.6 secs]",
                "[CMS-concurrent-abortable-preclean-start]", " [Times: user=1.0 sys=0.0, real=1.0 secs]", " ", "[CMS"};
        compare(OLD_NESTED, current(Jdk8GcLogParser.class, "NESTED_CMS_CONC"), new String[]{""}, cmsTok, 10, 100_000, false);
    }

    private static Pattern current(Class<?> c, String field) throws Exception {
        Field f = c.getDeclaredField(field);
        f.setAccessible(true);
        return (Pattern) f.get(null);
    }

    private static void compare(Pattern old, Pattern now, String[] head, String[] tok, int maxTok, int rounds, boolean whole) {
        Random rnd = new Random(7003);
        int hits = 0;
        for (int i = 0; i < rounds; i++) {
            StringBuilder sb = new StringBuilder(head[rnd.nextInt(head.length)]);
            for (int k = rnd.nextInt(maxTok + 1); k > 0; k--) sb.append(tok[rnd.nextInt(tok.length)]);
            if (assertSame(old, now, sb.toString(), whole)) hits++;
        }
        assertTrue(hits > rounds / 100, "일치하는 입력이 너무 적어 대조가 되지 않는다: " + hits);
    }

    private static boolean assertSame(Pattern old, Pattern now, String s, boolean whole) {
        List<String> a = groups(old, s, whole), b = groups(now, s, whole);
        assertEquals(a, b, () -> "입력: [" + s + "]");
        return !a.isEmpty();
    }

    private static List<String> groups(Pattern p, String s, boolean whole) {
        List<String> out = new ArrayList<>();
        Matcher m = p.matcher(s);
        while (whole ? out.isEmpty() && m.matches() : m.find()) {
            out.add("@" + m.start() + "-" + m.end());
            for (int g = 1; g <= m.groupCount(); g++) out.add(m.group(g));
        }
        return out;
    }

    // ── 시간·스택 ───────────────────────────────────────────────

    private static final int N = 4060;   // 줄 상한(4096자) 바로 아래

    @Test
    @DisplayName("통합 로깅 — 조작한 줄 200개가 몇 초 안에 끝난다")
    void hostileUnifiedLinesAreCheap() {
        String[] hostile = {
                "Pause A" + " ".repeat(N) + "x", "Pause A" + " ".repeat(N) + "(", "Concurrent A" + " a".repeat(N / 2) + "!",
                "Pause A (x)" + " ".repeat(N) + "x", "Pause A " + "1".repeat(N), "Pause A 1M->" + "1".repeat(N),
                "Pause A" + " (a)".repeat(N / 4) + "x", "Pause A (" + "a".repeat(N), "Pause A " + "(".repeat(N),
                "Pause A (" + "()".repeat(N / 2)};
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            UnifiedGcLogParser p = new UnifiedGcLogParser(new GcLogTestSupport.Recorder(), 1_000_000);
            int n = 0;
            for (int i = 0; i < 20; i++) for (String h : hostile) {
                for (String tag : new String[]{"gc", "gc,start", "gc,heap", "gc,cpu"}) p.feedLine(++n, "[1.0s][info][" + tag + "] GC(1) " + h);
            }
            p.finish();
        });
    }

    @Test
    @DisplayName("JDK 8 — 여러 줄을 이은 32KB 이벤트도 몇 초 안에 끝난다")
    void hostileJdk8EventsAreCheap() {
        String[] hostile = {"1".repeat(N), "1(".repeat(N / 2), "1.1".repeat(N / 3), "1->".repeat(N / 3), "1(1)".repeat(N / 4),
                "(".repeat(N), "()".repeat(N / 2), " ".repeat(N), "[CMS-concurrent-a]" + "1".repeat(N), "a ".repeat(N / 2)};
        assertTimeoutPreemptively(Duration.ofSeconds(15), () -> {
            for (String open : new String[]{"1.0: [GC (", "1.0: [Full GC (", "1.0: [GC pause (", "1.0: [GC "}) for (String h : hostile) {
                String[] lines = new String[9];
                lines[0] = open + h;
                for (int i = 1; i < 8; i++) lines[i] = h;
                lines[8] = "]".repeat(40) + ", 0.1 secs]";
                GcLogTestSupport.runJdk8(lines);
            }
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"[Full GC (", "[GC pause (", "[GC ("})
    @DisplayName("괄호 안이 길어도 StackOverflowError 가 나지 않고 원인을 읽는다")
    void longCauseDoesNotOverflowStack(String open) throws Exception {
        Throwable[] err = new Throwable[1];
        int[] events = new int[1];
        // 분석 스레드 기본값보다 작은 스택으로 돌려 여유까지 확인한다
        Thread t = new Thread(null, () -> {
            try {
                events[0] = GcLogTestSupport.runJdk8("1.234: " + open + "a".repeat(N) + ") 10M->5M(20M), 0.1 secs]").events.size();
            } catch (Throwable e) { err[0] = e; }
        }, "small-stack", 256 * 1024);
        t.start();
        t.join(10_000);
        assertEquals(null, err[0]);
        assertEquals(1, events[0]);
    }

    // ── 시간 제한 ───────────────────────────────────────────────

    @Test
    @DisplayName("줄 수가 2,000 에 못 미쳐도 1초마다 시간 제한·취소를 확인한다")
    void progressIsReportedByTimeToo() {
        String line = "[1.0s][info][gc] GC(1) Pause Young (Normal) (G1 Evacuation Pause) 14M->2M(258M) 3.3ms\n";
        InputStream slow = new InputStream() {
            int sent;
            @Override public int read() { throw new UnsupportedOperationException(); }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                if (sent == 250) return -1;
                if (sent == 225) {
                    try { Thread.sleep(1_100); } catch (InterruptedException e) { throw new IOException(e); }
                }
                sent++;
                byte[] l = line.getBytes(StandardCharsets.UTF_8);
                System.arraycopy(l, 0, b, off, l.length);
                return l.length;
            }
        };
        long[] at = new long[1];
        GcLogEngine.GcLogException ex = assertThrows(GcLogEngine.GcLogException.class, () ->
                GcLogEngine.analyze(slow, ParseLimits.DEFAULT, null, (bytes, lines, events) -> {
                    at[0] = lines;
                    throw new GcLogEngine.GcLogException("TIMEOUT", "시간 초과");
                }));
        assertEquals("TIMEOUT", ex.code());
        assertTrue(at[0] < 250, "마지막 줄까지 읽은 뒤에야 확인했다: " + at[0]);
    }
}
