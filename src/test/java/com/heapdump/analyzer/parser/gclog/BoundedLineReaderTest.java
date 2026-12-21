package com.heapdump.analyzer.parser.gclog;

import com.heapdump.analyzer.model.GcLogResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 줄 길이 상한 리더 (2026-12-19, 보안 조치 S3-002 — GC_LOG.md 함정 121).
 *
 * <p>고정하는 것: ① 줄 끝 처리는 {@code BufferedReader.readLine} 과 같다(GC 파싱 결과가 바뀌지 않게)
 * ② 긴 줄은 <b>읽는 도중에</b> 잘려 줄 버퍼가 상한을 넘지 않는다 ③ 전체 상한에서 EOF 로 끝난다
 * ④ 엔진이 개행 없는 gz 를 받아도 힙에 쌓지 않고 '형식 아님' 으로 끝난다.
 */
class BoundedLineReaderTest {

    private static List<String> readAll(BoundedLineReader r) throws IOException {
        List<String> out = new ArrayList<>();
        String l;
        while ((l = r.readLine()) != null) out.add(l);
        return out;
    }

    private static List<String> readAllBuffered(String text) throws IOException {
        List<String> out = new ArrayList<>();
        BufferedReader r = new BufferedReader(new StringReader(text));
        String l;
        while ((l = r.readLine()) != null) out.add(l);
        return out;
    }

    /** 내용을 메모리에 만들지 않고 같은 글자를 {@code count} 개 내보낸다(음수면 끝없이). 뒤에 {@code tail} 을 붙인다. */
    private static final class RepeatReader extends Reader {
        private final char c;
        private long remain;
        private final String tail;
        private int tailPos;
        RepeatReader(char c, long count, String tail) { this.c = c; this.remain = count; this.tail = tail; }
        @Override public int read(char[] cbuf, int off, int len) {
            if (len == 0) return 0;
            int n = 0;
            while (n < len && remain != 0) { cbuf[off + n++] = c; if (remain > 0) remain--; }
            while (n < len && tailPos < tail.length()) cbuf[off + n++] = tail.charAt(tailPos++);
            return n == 0 ? -1 : n;
        }
        @Override public void close() {}
    }

    @Test
    @DisplayName("줄 끝(\\n·\\r·\\r\\n)·빈 줄·끝 개행 없음·유니코드 — BufferedReader.readLine 과 같다")
    void matchesBufferedReader() throws IOException {
        String[] inputs = {
                "", "a", "a\n", "a\nb", "a\nb\n", "\n", "\n\n", "\r", "\r\r", "\r\n", "\r\n\r\n",
                "a\rb\nc\r\nd", "a\r\n\nb", "a\r\r\nb", "한글 줄\n둘째\r\n", "\tTab\u0007bell\u001b[0m\n",
                "[0.003s][info][gc] Using G1\n[1.003s][info][gc] GC(0) Pause Young 60M->10M(258M) 3.000ms\n"
        };
        for (String in : inputs) {
            assertEquals(readAllBuffered(in), readAll(new BoundedLineReader(new StringReader(in), 4096)),
                    "입력 " + in.replace("\r", "\\r").replace("\n", "\\n"));
        }
    }

    @Test
    @DisplayName("32KB 버퍼 경계에 걸친 CRLF 도 한 줄 끝으로 본다")
    void crlfAcrossBufferBoundary() throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("x".repeat((1 << 15) - 1)).append("\r\n").append("next\n");
        List<String> got = readAll(new BoundedLineReader(new StringReader(sb.toString()), 1 << 16));
        assertEquals(readAllBuffered(sb.toString()), got);
    }

    @Test
    @DisplayName("개행 없는 5천만 글자 — 앞 상한만 남기고 줄 끝까지 버린 뒤 다음 줄은 온전하다")
    void truncatesWhileReading() throws IOException {
        BoundedLineReader r = new BoundedLineReader(new RepeatReader('A', 50_000_000L, "\nnext line\n"), 4096);
        String first = r.readLine();
        assertEquals(4096, first.length(), "줄 버퍼가 상한을 넘으면 안 된다");
        assertEquals("next line", r.readLine());
        assertNull(r.readLine());
        assertEquals(1, r.truncatedLines());
        assertFalse(r.limitHit());
    }

    @Test
    @DisplayName("전체 상한 — 끝없는 입력도 상한만큼 읽고 EOF 로 끝난다(예외 없음)")
    void totalLimitEndsAsEof() throws IOException {
        BoundedLineReader r = new BoundedLineReader(new RepeatReader('B', -1, ""), 4096, 1 << 20);
        String only = r.readLine();
        assertEquals(4096, only.length(), "상한에 걸린 줄은 모은 부분을 돌려준다");
        assertNull(r.readLine());
        assertTrue(r.limitHit());
        assertTrue(r.totalChars() <= (1 << 20), "상한을 넘겨 읽으면 안 된다: " + r.totalChars());
    }

    @Test
    @DisplayName("엔진 — 개행 없는 gz(해제 64MB)는 힙에 쌓지 않고 NOT_GC_LOG 로 끝난다")
    void engineNoNewlineGzip() throws IOException {
        byte[] gz = gzipRepeated('A', 64L << 20);
        GcLogEngine.GcLogException e = assertThrows(GcLogEngine.GcLogException.class,
                () -> GcLogEngine.analyze(new ByteArrayInputStream(gz), ParseLimits.DEFAULT, null, null));
        assertEquals("NOT_GC_LOG", e.code());
    }

    @Test
    @DisplayName("엔진 — 긴 줄 하나는 잘리고 집계되며, 앞뒤 GC 이벤트는 그대로 파싱된다")
    void engineLongLineStillCounted() throws IOException {
        String head = "[2026-09-14T00:52:33.485+0900][0.003s][info][gc] Using G1\n";
        String ev = "[2026-09-14T00:52:34.485+0900][1.003s][info][gc] GC(0) Pause Young (Normal) (G1 Evacuation Pause) 60M->10M(258M) 3.000ms\n";
        GcLogResult plain = GcLogTestSupport.engine(head + ev);
        GcLogResult withLong = GcLogTestSupport.engine(head + "[2026-09-14T00:52:34.000+0900][0.900s][info][gc] " + "Z".repeat(20_000) + "\n" + ev);
        assertEquals(plain.getKpi().getEventCount(), withLong.getKpi().getEventCount());
        assertEquals(1, withLong.getMeta().getTruncatedLines());
        assertTrue(withLong.getMeta().isTruncated());
        assertEquals(0, plain.getMeta().getTruncatedLines());
    }

    static byte[] gzipRepeated(char c, long count) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(bos)) {
            byte[] chunk = String.valueOf(c).repeat(1 << 16).getBytes(StandardCharsets.US_ASCII);
            for (long left = count; left > 0; left -= chunk.length) gz.write(chunk, 0, (int) Math.min(chunk.length, left));
        }
        return bos.toByteArray();
    }
}
