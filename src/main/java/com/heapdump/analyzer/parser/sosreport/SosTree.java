package com.heapdump.analyzer.parser.sosreport;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.zip.GZIPInputStream;

/**
 * 풀어 놓은 sosreport 트리를 읽는 창구. 모든 읽기는 <b>실제 경로가 루트 안</b>일 때만 한다 —
 * 해제 단계({@code SafeArchive})가 밖을 가리키는 링크를 만들지 않지만, 읽는 쪽에서도 한 번 더 막는다.
 * 읽는 양은 늘 상한이 있다(개행 없는 거대 파일로 힙이 터지지 않게 — 함정 121).
 */
public final class SosTree {

    /** 작은 텍스트 파일 한 개를 통째로 읽을 때의 상한. */
    public static final int SMALL = 256 * 1024;
    /** 표 형태 출력(ps·df·sysctl)을 읽을 때의 상한. */
    public static final int MEDIUM = 4 * 1024 * 1024;

    private final Path root;

    public SosTree(File dir) throws IOException {
        this.root = dir.toPath().toRealPath();
    }

    public Path root() { return root; }

    /** 루트 안의 일반 파일이면 그 경로, 아니면 null. */
    public Path resolve(String rel) {
        if (rel == null || rel.isEmpty() || rel.startsWith("/")) return null;
        try {
            Path p = root.resolve(rel).normalize();
            if (!p.startsWith(root) || !Files.exists(p)) return null;
            Path real = p.toRealPath();
            return real.startsWith(root) ? real : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    public boolean isFile(String rel) {
        Path p = resolve(rel);
        return p != null && Files.isRegularFile(p);
    }

    /** 후보 가운데 처음 있는 파일의 상대 경로. 없으면 null. */
    public String first(String... candidates) {
        for (String c : candidates) if (isFile(c)) return c;
        return null;
    }

    /** 디렉토리 바로 아래 파일 이름(정렬). 없으면 빈 목록. */
    public List<String> list(String relDir) {
        Path p = "".equals(relDir) ? root : resolve(relDir);
        if (p == null || !Files.isDirectory(p)) return List.of();
        List<String> out = new ArrayList<>();
        try (var s = Files.list(p)) {
            s.limit(5000).forEach(x -> out.add(x.getFileName().toString()));
        } catch (IOException e) {
            return List.of();
        }
        Collections.sort(out);
        return out;
    }

    /** 파일 앞부분을 문자열로(UTF-8, 깨진 바이트는 대체 문자). 없으면 null. */
    public String text(String rel, int maxBytes) {
        Path p = resolve(rel);
        if (p == null || !Files.isRegularFile(p)) return null;
        try (InputStream in = Files.newInputStream(p)) {
            return new String(in.readNBytes(maxBytes), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    /** 줄 목록(상한 안에서). 없으면 빈 목록. */
    public List<String> lines(String rel, int maxBytes) {
        String t = text(rel, maxBytes);
        if (t == null) return List.of();
        List<String> out = new ArrayList<>();
        for (String l : t.split("\n", -1)) out.add(l.endsWith("\r") ? l.substring(0, l.length() - 1) : l);
        if (!out.isEmpty() && out.get(out.size() - 1).isEmpty()) out.remove(out.size() - 1);
        return out;
    }

    /** 첫 줄(trim). 없거나 비었으면 null. */
    public String firstLine(String rel) {
        String t = text(rel, 8192);
        if (t == null) return null;
        for (String l : t.split("\n")) {
            String s = l.trim();
            if (!s.isEmpty()) return s;
        }
        return null;
    }

    /** 스트림으로 연다({@code .gz} 는 풀어서). 없으면 null. */
    public InputStream open(String rel) throws IOException {
        Path p = resolve(rel);
        if (p == null || !Files.isRegularFile(p)) return null;
        InputStream in = new BufferedInputStream(Files.newInputStream(p), 1 << 16);
        if (rel.endsWith(".gz")) {
            try {
                return new GZIPInputStream(in, 1 << 16);
            } catch (IOException e) {
                in.close();
                throw e;
            }
        }
        return in;
    }

    public long size(String rel) {
        Path p = resolve(rel);
        try {
            return p == null ? 0 : Files.size(p);
        } catch (IOException e) {
            return 0;
        }
    }
}
