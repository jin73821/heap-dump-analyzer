package com.heapdump.analyzer.parser.threaddump;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Random;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 스레드 덤프 형식 확인의 비용 (보안 조치 S7-004, THREAD_DUMP.md 함정 160).
 * 판정은 공개 정규식({@code THREAD_RE}·{@code HEADER_RE} — 브라우저와 같은 글자)과 같아야 하므로 무작위 입력으로 대조한다.
 */
class ThreadDumpSniffCostTest {

    private static final Pattern THREAD = Pattern.compile(ThreadDumpFormatDetector.THREAD_RE);
    private static final Pattern HEADER = Pattern.compile(ThreadDumpFormatDetector.HEADER_RE);

    @Test
    @DisplayName("스레드 줄·헤더 판정은 정규식과 같다 — 무작위 60만 건")
    void sameAsRegex() {
        String[] thread = {"\"", "\" ", " \"", "a", " ", "tid=0x1f", " tid=0x0 ", "nid=0x2", " nid=77", "nid=0x", "xtid=0x1 nid=3",
                "tid=0x1 nid=3", "tid=0x1 nid=3z", "_", "\u2028", "\u0085", "\r", "가"};
        String[] header = {"Full thread dump ", "Full thread dump", "VM (", "VM ", "(", ")", "):", ":", "x", " ", "\u2029", "\n"};
        Random rnd = new Random(20270102);
        int hitT = 0, hitH = 0;
        for (int i = 0; i < 300_000; i++) {
            String t = random(rnd, thread, i % 3 == 0 ? "" : "\""), h = random(rnd, header, i % 2 == 0 ? "" : "Full thread dump ");
            boolean et = THREAD.matcher(t).find(), eh = HEADER.matcher(h).find();
            assertEquals(et, ThreadDumpFormatDetector.isThreadLine(t), () -> "[" + t + "]");
            assertEquals(eh, ThreadDumpFormatDetector.isHeaderLine(h), () -> "[" + h + "]");
            if (et) hitT++;
            if (eh) hitH++;
        }
        assertTrue(hitT > 1000 && hitH > 1000, hitT + "/" + hitH);
    }

    private static String random(Random r, String[] tok, String head) {
        StringBuilder sb = new StringBuilder(head);
        for (int n = r.nextInt(9); n >= 0; n--) sb.append(tok[r.nextInt(tok.length)]);
        return sb.toString();
    }

    /** 같은 줄을 {@code lines} 번 내는 스트림. */
    private static InputStream repeat(String line, long lines) {
        byte[] b = (line + "\n").getBytes(StandardCharsets.UTF_8);
        return new InputStream() {
            long left = lines * b.length;
            int pos;
            @Override public int read() { throw new UnsupportedOperationException(); }
            @Override public int read(byte[] o, int off, int len) {
                if (left <= 0) return -1;
                int n = (int) Math.min(Math.min(len, b.length - pos), left);
                System.arraycopy(b, pos, o, off, n);
                pos = (pos + n) % b.length;
                left -= n;
                return n;
            }
        };
    }

    @Test
    @DisplayName("따옴표·헤더 조각이 반복되는 줄 5만 개도 몇 초 안에 끝난다(종전 한 줄 3ms — 160초)")
    void craftedLinesAreCheap() {
        String quotes = "\"" + "a\" ".repeat(300) + "tid=0xZ";
        String heads = "Full thread dump ".repeat(25) + "VM (".repeat(140);
        for (String line : new String[]{quotes, "\"" + "a\" ".repeat(150) + "tid=0x1 ".repeat(60), heads}) {
            ThreadDumpFormatDetector.Sniff s = assertTimeoutPreemptively(Duration.ofSeconds(15), () ->
                    ThreadDumpFormatDetector.scan(new java.io.BufferedInputStream(repeat(line, 50_000), 1 << 16), 1L << 30, 4096));
            assertEquals(ThreadDumpFormatDetector.Kind.UNKNOWN, s.kind());
            assertEquals(50_000, s.linesScanned());
        }
    }

    @Test
    @DisplayName("시간 상한을 넘기면 예외로 끝난다")
    void stopsAtTimeLimit() {
        assertThrows(ThreadDumpFormatDetector.ScanTimeoutException.class, () ->
                ThreadDumpFormatDetector.scan(new java.io.BufferedInputStream(repeat("plain log line", 50_000_000), 1 << 16), 1L << 30, 4096, 50));
        assertDoesNotThrow(() -> ThreadDumpFormatDetector.scan(new ByteArrayInputStream("x\n".getBytes()), 1L << 30, 4096, 0));
    }
}
