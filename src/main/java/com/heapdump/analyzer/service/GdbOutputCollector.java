package com.heapdump.analyzer.service;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Consumer;

/**
 * gdb 출력을 상한까지만 모은다 (보안 조치 S7-006, 2027-01-02).
 *
 * <p>종전엔 출력을 모두 메모리에 쌓고 줄마다 화면으로 보냈다. 무한 재귀로 죽은 코어는 수십 MB 를 내고, 60MB 면 512MB 힙이 고갈됐다.
 * <ul>
 *   <li><b>섹션마다</b> 상한을 둔다 — 스택이 길어도 뒤에 나오는 메모리 매핑·디스어셈블리는 남는다.</li>
 *   <li>전체 상한에 닿으면 읽기를 끝낸다({@link #totalLimitHit()} — 호출자가 gdb 를 종료한다).</li>
 *   <li>한 줄도 {@link #MAX_LINE_CHARS} 까지만 남긴다(개행 없는 출력).</li>
 *   <li>화면에는 한 번 읽은 만큼(최대 8K 글자)을 묶어 보낸다.</li>
 * </ul>
 */
final class GdbOutputCollector {

    static final int MAX_SECTION_CHARS = 3 * 1024 * 1024;
    static final int MAX_TOTAL_CHARS = 8 * 1024 * 1024;
    static final int MAX_LINE_CHARS = 16 * 1024;

    private final String sectionPrefix;
    private final int maxSection, maxTotal, maxLine;
    private final StringBuilder out = new StringBuilder();
    private final StringBuilder line = new StringBuilder(256);
    private final Set<String> cutSections = new LinkedHashSet<>();
    private String section = "머리말";
    private int sectionStart;
    private boolean lineOver, sectionCut, totalHit;

    GdbOutputCollector(String sectionPrefix) {
        this(sectionPrefix, MAX_SECTION_CHARS, MAX_TOTAL_CHARS, MAX_LINE_CHARS);
    }

    GdbOutputCollector(String sectionPrefix, int maxSection, int maxTotal, int maxLine) {
        this.sectionPrefix = sectionPrefix;
        this.maxSection = maxSection;
        this.maxTotal = maxTotal;
        this.maxLine = maxLine;
    }

    /** 끝이나 전체 상한까지 읽는다. {@code onBatch} 는 새로 모은 줄 묶음(줄바꿈으로 이은 것, 끝 줄바꿈 없음)을 받는다. */
    void collect(InputStream in, Consumer<String> onBatch) throws IOException {
        Reader r = new InputStreamReader(in, StandardCharsets.UTF_8);
        char[] buf = new char[8192];
        int n;
        while ((n = r.read(buf)) >= 0) {
            String batch = accept(buf, n, false);
            if (!batch.isEmpty()) onBatch.accept(batch);
            if (totalLimitHit()) return;
        }
        String last = accept(buf, 0, true);
        if (!last.isEmpty()) onBatch.accept(last);
    }

    private synchronized String accept(char[] buf, int n, boolean eof) {
        int from = out.length();
        for (int i = 0; i < n && !totalHit; i++) {
            char c = buf[i];
            if (c == '\n') endLine();
            else if (c != '\r') {
                if (line.length() < maxLine) line.append(c);
                else lineOver = true;
            }
        }
        if (eof && !totalHit && line.length() > 0) endLine();
        int to = out.length();
        return to > from ? out.substring(from, to - 1) : "";
    }

    private void endLine() {
        if (lineOver) line.append(" …(줄 생략)");
        lineOver = false;
        if (line.indexOf(sectionPrefix) == 0) {
            section = line.substring(sectionPrefix.length()).replace("===", "").trim();
            sectionStart = out.length();
            sectionCut = false;
        }
        int len = line.length() + 1;
        if (out.length() + len > maxTotal) {
            totalHit = true;
            cut();
        } else if (out.length() - sectionStart + len > maxSection) {
            cut();
        } else if (!sectionCut) {
            out.append(line).append('\n');
        }
        line.setLength(0);
    }

    private void cut() {
        if (sectionCut) return;
        sectionCut = true;
        cutSections.add(section);
        out.append("(gdb 출력이 너무 길어 이 뒤는 생략했습니다)\n");
    }

    synchronized String text() { return out.toString(); }

    synchronized int length() { return out.length(); }

    /** 전체 상한에 닿아 읽기를 멈췄다 — 뒤의 섹션은 통째로 없다. */
    synchronized boolean totalLimitHit() { return totalHit; }

    /** 일부가 생략된 섹션 이름. */
    synchronized Set<String> cutSections() { return new LinkedHashSet<>(cutSections); }
}
