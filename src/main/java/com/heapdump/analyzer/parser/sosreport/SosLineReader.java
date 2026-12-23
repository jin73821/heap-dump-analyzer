package com.heapdump.analyzer.parser.sosreport;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * 상한 있는 줄 리더 — 한 줄이 {@code maxLineChars} 를 넘으면 넘는 부분을 버리고, 제어 문자는 뺀다.
 * {@code BufferedReader.readLine} 은 개행 없는 입력에서 줄 하나를 통째로 힙에 올린다(함정 121).
 */
public final class SosLineReader implements AutoCloseable {

    private final Reader reader;
    private final int maxLineChars;
    private final char[] buf = new char[1 << 15];
    private int pos, len;
    private boolean eof;
    private long chars;
    private final StringBuilder sb = new StringBuilder(256);

    public SosLineReader(InputStream in, int maxLineChars) {
        var dec = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE);
        this.reader = new InputStreamReader(in, dec);
        this.maxLineChars = Math.max(64, maxLineChars);
    }

    /** 다음 줄. 끝이면 null. */
    public String readLine() throws IOException {
        if (eof) return null;
        sb.setLength(0);
        boolean any = false;
        while (true) {
            if (pos >= len) {
                len = reader.read(buf, 0, buf.length);
                pos = 0;
                if (len <= 0) { eof = true; break; }
                chars += len;
            }
            char c = buf[pos++];
            any = true;
            if (c == '\n') break;
            if (c == '\r' || (c < 0x20 && c != '\t') || c == 0x7F) continue;
            if (sb.length() < maxLineChars) sb.append(c);
        }
        return any ? sb.toString() : null;
    }

    /** 지금까지 읽은 문자 수(진행·상한 판단용 근사치). */
    public long chars() { return chars; }

    @Override public void close() throws IOException { reader.close(); }
}
