package com.heapdump.analyzer.parser.gclog;

import java.io.IOException;
import java.io.Reader;

/**
 * 줄 길이에 상한이 있는 줄 리더 (2026-12-19, 보안 조치 S3-002).
 *
 * <p>{@link java.io.BufferedReader#readLine()} 은 줄 끝을 만날 때까지 한 줄을 통째로 모은다. 그래서 개행이 없는 큰 내용을
 * gzip 으로 올리면 해제된 내용 전체가 문자열 하나로 쌓여 앱 힙이 바닥난다(583KB gz → 512MB 힙 OOM 재현).
 * 이 리더는 <b>읽는 도중에</b> 자른다 — 줄마다 앞 {@code maxLineChars} 글자만 남기고 나머지는 줄 끝까지 버린다.
 *
 * <p>그 밖의 동작은 {@code BufferedReader.readLine} 과 같다(GC 파싱 결과를 바꾸지 않으려고 일부러 맞췄다).
 * <ul>
 *   <li>줄 끝은 {@code \n}·{@code \r}·{@code \r\n} 셋이다. 끝 문자는 돌려주지 않는다.</li>
 *   <li>마지막 줄에 줄 끝이 없어도 그 줄을 돌려주고, 그다음에 {@code null}.</li>
 *   <li>제어문자·ANSI 를 지우지 않는다 — 스레드 덤프의 {@code ThreadDumpEngine.LineReader} 와 다른 점이다.</li>
 * </ul>
 *
 * <p>{@code maxTotalChars} 를 주면 그만큼 읽은 뒤 예외 없이 EOF 처럼 끝내고 {@link #limitHit()} 로 알린다.
 * 형식 판별처럼 앞부분만 보면 되는 곳에서, 개행 없는 내용을 끝까지 푸느라 시간을 쓰지 않게 한다.
 * 상한이 걸린 줄은 그때까지 모은 부분을 마지막 줄로 돌려준다.
 */
public final class BoundedLineReader {

    /** 형식 판별·머리 읽기에서 읽을 최대 글자 수. 정상 로그의 200줄·64KB 판별보다 넉넉하다. */
    public static final long SNIFF_MAX_CHARS = 4L << 20;

    private final Reader in;
    private final int maxLineChars;
    private final long maxTotalChars;
    private final char[] buf = new char[1 << 15];
    private int pos, len;
    private boolean eof, limit, skipLf;
    private long total, truncated;
    private final StringBuilder sb = new StringBuilder(256);

    /** 전체 글자 수 상한 없이(바이트 상한은 호출자의 스트림이 건다) 줄 길이만 묶는다. */
    public BoundedLineReader(Reader in, int maxLineChars) {
        this(in, maxLineChars, Long.MAX_VALUE);
    }

    /**
     * @param maxLineChars  줄마다 남길 최대 글자 수(1 이상)
     * @param maxTotalChars 이만큼 읽으면 EOF 로 끝낸다(줄 끝 문자와 버린 글자 포함)
     */
    public BoundedLineReader(Reader in, int maxLineChars, long maxTotalChars) {
        if (in == null) throw new IllegalArgumentException("in");
        this.in = in;
        this.maxLineChars = Math.max(1, maxLineChars);
        this.maxTotalChars = maxTotalChars <= 0 ? Long.MAX_VALUE : maxTotalChars;
    }

    /** 다음 줄(줄 끝 문자 제외, 최대 {@code maxLineChars} 글자). 더 없으면 {@code null}. */
    public String readLine() throws IOException {
        if (eof) return null;
        sb.setLength(0);
        boolean any = false, over = false;
        while (true) {
            if (pos >= len) {
                if (total >= maxTotalChars) { limit = true; eof = true; break; }
                int want = (int) Math.min(buf.length, maxTotalChars - total);
                len = in.read(buf, 0, want);
                pos = 0;
                if (len <= 0) { len = 0; eof = true; break; }
                total += len;
            }
            char c = buf[pos++];
            if (skipLf) {
                skipLf = false;
                if (c == '\n') continue;   // CRLF 의 LF — 앞 줄에 이미 끝났다
            }
            if (c == '\n') { any = true; break; }
            if (c == '\r') { skipLf = true; any = true; break; }
            any = true;
            if (sb.length() < maxLineChars) sb.append(c);
            else over = true;
        }
        if (over) truncated++;
        if (!any) return null;
        return sb.toString();
    }

    /** {@code maxTotalChars} 에 걸려 끝났는가. */
    public boolean limitHit() { return limit; }

    /** 잘린 줄 수. */
    public long truncatedLines() { return truncated; }

    /** 지금까지 읽은 글자 수(줄 끝 문자와 버린 글자 포함). */
    public long totalChars() { return total; }
}
