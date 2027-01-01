package com.heapdump.analyzer.util;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * tar(.gz/.bz2/.xz) 아카이브를 안전하게 읽는 단일 출처(2026-12-23, sosreport 분석).
 *
 * <p>코어 덤프 sysroot 번들({@code CoreDumpSysrootService})은 "위반 하나에 전체 중단 + 링크는 만들지 않음" 이지만,
 * sosreport 는 엔트리가 2만 개를 넘고 최상위 바로가기({@code free → sos_commands/memory/free})를 도구가 읽으므로
 * 정책이 다르다 — <b>위반 엔트리는 건너뛰고 세며, 트리 안을 가리키는 심볼릭 링크만 검증 뒤에 만든다.</b>
 *
 * <h3>지키는 것</h3>
 * <ol>
 *   <li>엔트리 이름: 절대 경로·{@code ..}·NUL 은 건너뛴다({@link #safeEntryName}).</li>
 *   <li>총량·엔트리 수 상한을 넘으면 {@link LimitExceededException} — 호출자가 해제 디렉토리를 지운다.</li>
 *   <li>파일 하나가 상한을 넘으면 그 파일만 건너뛰고 이름을 남긴다.</li>
 *   <li>심볼릭 링크는 <b>모든 파일을 쓴 뒤에</b> 만든다. 파일을 링크를 거쳐 쓰는 일이 없고,
 *       링크마다 실제 경로({@code toRealPath})가 해제 루트 안인지 확인한다 — 글자만 정규화하면
 *       {@code a → d/y/../..}(y 가 상위를 가리키는 링크)처럼 링크를 거쳐 밖으로 나가는 조합을 놓친다.</li>
 *   <li>하드 링크·장치·FIFO 는 만들지 않는다.</li>
 *   <li>xz 는 메모리 상한을 두고 연다(운영 힙 512MB).</li>
 * </ol>
 */
public final class SafeArchive {

    private SafeArchive() {}

    public enum Format { GZIP, BZIP2, XZ, ZIP, TAR, UNKNOWN }

    /** 엔트리 종류 — 색인 JSON 에 한 글자로 싣는다. */
    public static final char TYPE_FILE = 'f', TYPE_DIR = 'd', TYPE_LINK = 'l';

    /** 아카이브 엔트리 하나(최상위 디렉토리를 뗀 경로). {@code link} 는 심볼릭 링크의 대상(그 밖에는 null). */
    public record Entry(String path, long size, char type, String link) {}

    /**
     * @param maxBytes     해제 총량 상한
     * @param maxEntries   엔트리 수 상한(디렉토리·링크 포함)
     * @param maxFileBytes 파일 하나의 상한 — 넘으면 그 파일만 건너뛴다
     * @param xzMemoryKb   xz 해제 메모리 상한(KiB). 0 이하면 상한 없음
     * @param maxIndex     색인에 담는 엔트리 수 상한(넘으면 {@link Report#indexTruncated})
     */
    public record Limits(long maxBytes, int maxEntries, long maxFileBytes, int xzMemoryKb, int maxIndex) {}

    /** 총량·엔트리 수 상한 초과. */
    public static class LimitExceededException extends IOException implements UserFacing {
        public LimitExceededException(String message) { super(message); }
    }

    /** 해제 결과. */
    public static final class Report {
        public String root;                 // 아카이브 최상위 디렉토리 이름
        public int files, dirs, links;
        public int skippedInvalid, skippedSpecial, skippedLinks, skippedLarge;
        public long bytes;
        public boolean indexTruncated;
        public final List<Entry> index = new ArrayList<>();
        public final List<String> largeNames = new ArrayList<>();
    }

    /** 진행 콜백 — 시간 초과·취소 검사에 쓴다(예외를 던져 중단한다). */
    public interface Tick { void tick(long bytes, int entries) throws IOException; }

    /** 스트리밍 방문자. {@code content} 는 일반 파일일 때만 읽을 수 있다. false 를 돌려주면 훑기를 끝낸다. */
    public interface Visitor { boolean visit(Entry entry, InputStream content) throws IOException; }

    // ── 형식 ────────────────────────────────────────────────────

    public static Format detect(File f) throws IOException {
        byte[] h = new byte[512];
        int n;
        try (InputStream in = new FileInputStream(f)) { n = in.readNBytes(h, 0, h.length); }
        return detect(h, n);
    }

    public static Format detect(byte[] h, int n) {
        if (n >= 2 && (h[0] & 0xff) == 0x1f && (h[1] & 0xff) == 0x8b) return Format.GZIP;
        if (n >= 3 && h[0] == 'B' && h[1] == 'Z' && h[2] == 'h') return Format.BZIP2;
        if (n >= 6 && (h[0] & 0xff) == 0xfd && h[1] == '7' && h[2] == 'z' && h[3] == 'X' && h[4] == 'Z' && h[5] == 0) return Format.XZ;
        if (n >= 4 && h[0] == 'P' && h[1] == 'K' && (h[2] == 3 || h[2] == 5) && (h[3] == 4 || h[3] == 6)) return Format.ZIP;
        if (n >= 262 && h[257] == 'u' && h[258] == 's' && h[259] == 't' && h[260] == 'a' && h[261] == 'r') return Format.TAR;
        return Format.UNKNOWN;
    }

    /**
     * 압축돼 있으면 풀어 주는 스트림(아니면 그대로). {@code in} 은 mark 를 지원해야 한다.
     * @param xzMemoryKb xz 메모리 상한(KiB), 0 이하면 상한 없음
     */
    public static InputStream openDecompressed(InputStream in, int xzMemoryKb) throws IOException {
        in.mark(8);
        byte[] h = new byte[6];
        int n = in.readNBytes(h, 0, h.length);
        in.reset();
        return switch (detect(h, n)) {
            case GZIP -> new GzipCompressorInputStream(in, true);
            case BZIP2 -> new BZip2CompressorInputStream(in, true);
            case XZ -> xzMemoryKb > 0 ? new XZCompressorInputStream(in, true, xzMemoryKb) : new XZCompressorInputStream(in, true);
            default -> in;
        };
    }

    private static TarArchiveInputStream openTar(File archive, int xzMemoryKb) throws IOException {
        InputStream raw = new BufferedInputStream(new FileInputStream(archive), 1 << 16);
        try {
            return new TarArchiveInputStream(new BufferedInputStream(openDecompressed(raw, xzMemoryKb), 1 << 16));
        } catch (IOException | RuntimeException e) {
            raw.close();
            throw e;
        }
    }

    // ── 이름 ────────────────────────────────────────────────────

    /** 안전한 상대 경로로 고친다({@code ./} 접두·끝 {@code /} 제거). 받아들일 수 없으면 null. */
    public static String safeEntryName(String name) {
        if (name == null) return null;
        String s = name;
        while (s.startsWith("./")) s = s.substring(2);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (s.isEmpty() || s.equals(".")) return null;
        // 백슬래시는 리눅스에서 평범한 이름 글자다(systemd 유닛 dev-disk-by\x2did…) — 막지 않는다
        if (s.indexOf('\0') >= 0 || s.startsWith("/")) return null;
        for (String seg : s.split("/", -1)) {
            if (seg.isEmpty() || seg.equals("..") || seg.equals(".")) return null;
        }
        return s;
    }

    /** 최상위 디렉토리를 뗀 경로. 최상위 자신이면 빈 문자열. */
    private static String stripRoot(String safe) {
        int i = safe.indexOf('/');
        return i < 0 ? "" : safe.substring(i + 1);
    }

    private static String rootOf(String safe) {
        int i = safe.indexOf('/');
        return i < 0 ? safe : safe.substring(0, i);
    }

    private static char typeOf(TarArchiveEntry e) {
        if (e.isDirectory()) return TYPE_DIR;
        if (e.isSymbolicLink()) return TYPE_LINK;
        if (e.isLink() || e.isCharacterDevice() || e.isBlockDevice() || e.isFIFO() || !e.isFile()) return 0;
        return TYPE_FILE;
    }

    // ── 해제 ────────────────────────────────────────────────────

    /**
     * tar 아카이브를 {@code dest} 에 푼다. <b>최상위 디렉토리 하나를 떼고</b> 푼다(sosreport 는 늘 {@code sosreport-호스트-날짜/} 하나다).
     * 실패하면 호출자가 {@code dest} 를 지운다.
     */
    public static Report extract(File archive, File dest, Limits lim, Tick tick) throws IOException {
        Files.createDirectories(dest.toPath());
        Path root = dest.toPath().toRealPath();
        Report rep = new Report();
        List<Entry> pendingLinks = new ArrayList<>();
        byte[] buf = new byte[1 << 16];
        int entries = 0;
        try (TarArchiveInputStream tar = openTar(archive, lim.xzMemoryKb())) {
            TarArchiveEntry e;
            while ((e = tar.getNextEntry()) != null) {
                if (++entries > lim.maxEntries()) {
                    throw new LimitExceededException("엔트리 수 상한(" + lim.maxEntries() + "개)을 넘었습니다.");
                }
                if (tick != null && (entries & 0xff) == 0) tick.tick(rep.bytes, entries);
                String safe = safeEntryName(e.getName());
                if (safe == null) { rep.skippedInvalid++; continue; }
                if (rep.root == null) rep.root = rootOf(safe);
                String rel = stripRoot(safe);
                if (rel.isEmpty()) continue;
                char type = typeOf(e);
                if (type == 0) { rep.skippedSpecial++; continue; }
                Path target = root.resolve(rel).normalize();
                if (!target.startsWith(root)) { rep.skippedInvalid++; continue; }
                if (type == TYPE_DIR) {
                    if (makeDirs(root, target)) { rep.dirs++; addIndex(rep, lim, new Entry(rel, 0, TYPE_DIR, null)); }
                    else rep.skippedInvalid++;
                    continue;
                }
                if (type == TYPE_LINK) {
                    pendingLinks.add(new Entry(rel, 0, TYPE_LINK, e.getLinkName()));
                    continue;
                }
                long declared = e.getSize();
                if (declared > lim.maxFileBytes()) {
                    rep.skippedLarge++;
                    if (rep.largeNames.size() < 50) rep.largeNames.add(rel);
                    addIndex(rep, lim, new Entry(rel, declared, TYPE_FILE, null));
                    continue;
                }
                if (!makeDirs(root, target.getParent()) || Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    rep.skippedInvalid++;
                    continue;
                }
                long written = 0;
                try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(target), 1 << 16)) {
                    int n;
                    while ((n = tar.read(buf)) != -1) {
                        written += n;
                        rep.bytes += n;
                        if (rep.bytes > lim.maxBytes()) {
                            throw new LimitExceededException("해제 용량 상한(" + (lim.maxBytes() >> 20) + " MB)을 넘었습니다.");
                        }
                        out.write(buf, 0, n);
                    }
                }
                rep.files++;
                addIndex(rep, lim, new Entry(rel, written, TYPE_FILE, null));
            }
        }
        // 링크는 마지막에 — 파일을 링크를 거쳐 쓰지 않게, 그리고 대상의 실제 경로를 확인할 수 있게
        for (Entry l : pendingLinks) {
            if (tick != null) tick.tick(rep.bytes, entries);
            if (createLinkInside(root, l)) { rep.links++; addIndex(rep, lim, l); }
            else rep.skippedLinks++;
        }
        return rep;
    }

    private static void addIndex(Report rep, Limits lim, Entry e) {
        if (rep.index.size() < lim.maxIndex()) rep.index.add(e);
        else rep.indexTruncated = true;
    }

    /** 루트 안에 디렉토리를 만든다. 중간에 디렉토리가 아닌 것(파일·링크)이 있으면 false. */
    private static boolean makeDirs(Path root, Path dir) throws IOException {
        if (dir == null || !dir.startsWith(root)) return false;
        if (Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return true;
        if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return false;
        if (!makeDirs(root, dir.getParent())) return false;
        Files.createDirectory(dir);
        return true;
    }

    /**
     * 상대 심볼릭 링크를 만든다 — 대상이 이미 있고 그 <b>실제 경로</b>가 루트 안일 때만.
     * 대상이 없는 링크(끊긴 링크, 아직 안 만든 링크를 가리키는 링크)는 만들지 않는다.
     */
    private static boolean createLinkInside(Path root, Entry l) {
        String to = l.link();
        if (to == null || to.isEmpty() || to.startsWith("/") || to.indexOf('\0') >= 0) return false;
        Path link = root.resolve(l.path()).normalize();
        if (!link.startsWith(root) || link.equals(root)) return false;
        try {
            Path parent = link.getParent();
            if (!makeDirs(root, parent)) return false;   // 상위가 없으면 만들고, 상위 어딘가가 링크·파일이면 만들지 않는다
            if (!parent.toRealPath().startsWith(root)) return false;
            if (Files.exists(link, LinkOption.NOFOLLOW_LINKS)) return false;
            Path resolved = parent.resolve(to);
            if (!Files.exists(resolved)) return false;
            if (!resolved.toRealPath().startsWith(root)) return false;
            Files.createSymbolicLink(link, Path.of(to));
            return true;
        } catch (IOException | UnsupportedOperationException | SecurityException | java.nio.file.InvalidPathException e) {
            return false;
        }
    }

    // ── 스트리밍 ────────────────────────────────────────────────

    /** 아카이브를 처음부터 훑으며 엔트리마다 방문자를 부른다(디스크에 쓰지 않는다). 이름이 안전하지 않은 엔트리는 건너뛴다. */
    public static void scan(File archive, int xzMemoryKb, Visitor visitor) throws IOException {
        try (TarArchiveInputStream tar = openTar(archive, xzMemoryKb)) {
            TarArchiveEntry e;
            while ((e = tar.getNextEntry()) != null) {
                String safe = safeEntryName(e.getName());
                if (safe == null) continue;
                String rel = stripRoot(safe);
                if (rel.isEmpty()) continue;
                char type = typeOf(e);
                if (type == 0) continue;
                Entry en = new Entry(rel, type == TYPE_FILE ? e.getSize() : 0, type, type == TYPE_LINK ? e.getLinkName() : null);
                if (!visitor.visit(en, tar)) return;
            }
        }
    }

    /**
     * 엔트리 하나의 일부를 읽는다. 없으면 null.
     * @param offset 건너뛸 바이트 수
     * @param limit  읽을 최대 바이트 수
     */
    public static byte[] readEntry(File archive, int xzMemoryKb, String path, long offset, int limit) throws IOException {
        byte[][] out = new byte[1][];
        scan(archive, xzMemoryKb, (en, in) -> {
            if (en.type() != TYPE_FILE || !en.path().equals(path)) return true;
            long skipped = 0;
            while (skipped < offset) {
                long s = in.skip(offset - skipped);
                if (s <= 0) break;
                skipped += s;
            }
            out[0] = in.readNBytes(Math.max(0, limit));
            return false;
        });
        return out[0];
    }

    /**
     * 심볼릭 링크 대상을 색인 경로로 푼다(글자 정규화). 루트를 벗어나면 null.
     * 화면이 링크를 눌렀을 때 대상 파일로 건너가는 데 쓴다 — 읽기는 어차피 색인에 있는 경로만 허용된다.
     */
    public static String resolveLink(String linkPath, String target) {
        if (linkPath == null || target == null || target.startsWith("/")) return null;
        java.util.ArrayDeque<String> stack = new java.util.ArrayDeque<>();
        String[] base = linkPath.split("/");
        for (int i = 0; i < base.length - 1; i++) stack.addLast(base[i]);
        for (String seg : target.split("/")) {
            if (seg.isEmpty() || seg.equals(".")) continue;
            if (seg.equals("..")) {
                if (stack.isEmpty()) return null;
                stack.removeLast();
            } else stack.addLast(seg);
        }
        return stack.isEmpty() ? null : String.join("/", stack);
    }

    /** 디렉토리 트리를 지운다(링크는 따라가지 않는다). 남은 것이 있으면 false. */
    public static boolean deleteTree(File dir) {
        if (dir == null || !Files.exists(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) return true;
        boolean[] ok = {true};
        try {
            Files.walkFileTree(dir.toPath(), new java.nio.file.SimpleFileVisitor<>() {
                @Override public java.nio.file.FileVisitResult visitFile(Path p, java.nio.file.attribute.BasicFileAttributes a) {
                    return del(p);
                }
                @Override public java.nio.file.FileVisitResult visitFileFailed(Path p, IOException e) {
                    return del(p);
                }
                @Override public java.nio.file.FileVisitResult postVisitDirectory(Path p, IOException e) {
                    return del(p);
                }
                private java.nio.file.FileVisitResult del(Path p) {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ex) {
                        ok[0] = false;
                    }
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            return false;
        }
        return ok[0];
    }
}
