package com.heapdump.analyzer.parser.threaddump;

import com.heapdump.analyzer.model.ThreadDumpResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 2026-12-03 원문 보기 — 화면의 줄 번호가 분석의 스냅샷 firstLine 과 같은 기준이어야 "스냅샷으로 이동" 이 그 줄에 떨어진다.
 */
class ThreadDumpRawViewTest {

    private static final long MAX = 8L * 1024 * 1024;

    private static ThreadDumpEngine.RawPage page(byte[] b, long from, int count) throws IOException {
        return ThreadDumpEngine.rawPage(new ByteArrayInputStream(b), from, count, MAX, 4096);
    }

    private static byte[] read(String name) throws IOException {
        try (InputStream in = ThreadDumpTestSupport.open(name)) { return in.readAllBytes(); }
    }

    @Test
    @DisplayName("실측 덤프 — 스냅샷마다 firstLine 번째 줄이 그 스냅샷의 시작(시각 줄 또는 Full thread dump)이다")
    void snapshotFirstLineMatches() throws IOException {
        for (String name : new String[]{"jdk21-3snap.txt", "jdk8-deadlock-3snap.txt", "jdk8-kill3-embedded.txt.gz"}) {
            byte[] b = read(name);
            ThreadDumpResult r = ThreadDumpEngine.analyze(() -> new ByteArrayInputStream(b), ThreadDumpLimits.DEFAULT, null);
            assertFalse(r.getSnapshots().isEmpty(), name);
            for (ThreadDumpResult.Snapshot s : r.getSnapshots()) {
                ThreadDumpEngine.RawPage p = page(b, s.getFirstLine(), 3);
                assertEquals(s.getFirstLine(), p.from());
                String joined = String.join("\n", p.lines());
                assertTrue(joined.contains("Full thread dump"), name + " 스냅샷 " + s.getIdx() + " — " + s.getFirstLine() + "번째 줄 근처가 덤프 시작이 아니다: " + joined);
            }
        }
    }

    @Test
    @DisplayName("쪽 나눔 — from·count·eof, 마지막 쪽을 꽉 채우면 eof, 파일보다 뒤면 빈 쪽")
    void paging() throws IOException {
        byte[] b = "a\nb\nc\nd\ne\n".getBytes(StandardCharsets.UTF_8);
        ThreadDumpEngine.RawPage p1 = page(b, 1, 2);
        assertEquals(List.of("a", "b"), p1.lines());
        assertFalse(p1.eof());
        ThreadDumpEngine.RawPage p2 = page(b, 4, 2);
        assertEquals(List.of("d", "e"), p2.lines());
        assertTrue(p2.eof(), "마지막 쪽을 꽉 채웠는데 '더 보기' 가 남는다");
        ThreadDumpEngine.RawPage p3 = page(b, 9, 5);
        assertTrue(p3.lines().isEmpty());
        assertTrue(p3.eof());
        assertEquals(1, page(b, -3, 1).from(), "1 보다 작은 시작은 1로");
    }

    @Test
    @DisplayName("분석과 같은 정리 — CR·CRLF·LF 각각 한 줄, ANSI·제어 문자 제거, 긴 줄 잘림 표시, gz 는 이름과 무관하게 푼다")
    void sameNormalization() throws IOException {
        byte[] b = "one\r\ntwo\rthree\n\u001B[31mred\u001B[0m\u0007\n".getBytes(StandardCharsets.UTF_8);
        ThreadDumpEngine.RawPage p = page(b, 1, 10);
        assertEquals(List.of("one", "two", "three", "red"), p.lines());
        assertTrue(p.eof());

        String longLine = "x".repeat(100);   // 줄 길이 상한은 최소 64자(LineReader)
        ThreadDumpEngine.RawPage cut = ThreadDumpEngine.rawPage(new ByteArrayInputStream(("ok\n" + longLine + "\nend\n").getBytes(StandardCharsets.UTF_8)), 1, 10, MAX, 64);
        assertEquals(List.of(2L), cut.cut(), "잘린 줄 번호가 정확하지 않다");
        assertEquals(64, cut.lines().get(1).length());
        assertEquals("end", cut.lines().get(2));

        ThreadDumpEngine.RawPage gz = page(ThreadDumpTestSupport.gzip("g1\ng2\n"), 2, 5);
        assertEquals(List.of("g2"), gz.lines());
    }

    @Test
    @DisplayName("크기 상한 — 분석과 같은 근사(읽기 버퍼 단위)에서 멈추고 limitHit")
    void sizeLimit() throws IOException {
        byte[] b = "0123456789\n".repeat(20_000).getBytes(StandardCharsets.UTF_8);   // 22만 자
        ThreadDumpEngine.RawPage p = ThreadDumpEngine.rawPage(new ByteArrayInputStream(b), 1, 20_000, 55, 4096);
        assertTrue(p.eof());
        assertTrue(p.limitHit());
        assertTrue(p.lines().size() < 20_000 / 4, "상한을 넘겨 끝까지 읽었다: " + p.lines().size());
        assertFalse(ThreadDumpEngine.rawPage(new ByteArrayInputStream(b), 1, 10, MAX, 4096).limitHit(), "상한 안인데 limitHit");
    }

    @Test
    @DisplayName("찾기 — from 이후 첫 줄(대소문자 무시), 없으면 eof, 시간 상한이면 timedOut + 본 데까지")
    void find() throws IOException {
        byte[] b = "Alpha\nbeta\nALPHA two\ngamma\n".getBytes(StandardCharsets.UTF_8);
        long far = System.nanoTime() + 60_000_000_000L;
        assertEquals(1L, ThreadDumpEngine.rawFind(new ByteArrayInputStream(b), 1, "alpha", MAX, 4096, far).line());
        assertEquals(3L, ThreadDumpEngine.rawFind(new ByteArrayInputStream(b), 2, "alpha", MAX, 4096, far).line());
        ThreadDumpEngine.RawFind none = ThreadDumpEngine.rawFind(new ByteArrayInputStream(b), 4, "alpha", MAX, 4096, far);
        assertNull(none.line());
        assertTrue(none.eof());
        assertEquals(4, none.scannedTo());

        byte[] big = "line\n".repeat(5000).getBytes(StandardCharsets.UTF_8);
        ThreadDumpEngine.RawFind late = ThreadDumpEngine.rawFind(new ByteArrayInputStream(big), 1, "nothing", MAX, 4096, System.nanoTime() - 1);
        assertTrue(late.timedOut());
        assertNull(late.line());
        assertTrue(late.scannedTo() > 0 && late.scannedTo() < 5000, "시간 상한을 넘겨도 끝까지 읽었다");
    }
}
