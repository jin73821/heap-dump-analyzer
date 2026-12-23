package com.heapdump.analyzer.util;

import com.heapdump.analyzer.parser.sosreport.SosFixtures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 아카이브 안전 해제 — 올린 사람이 만든 tar 가 해제 디렉토리 밖을 쓰거나 읽게 하지 못한다.
 * 픽스처는 전부 코드로 만든다(실제 sosreport 는 저장소에 넣지 않는다).
 */
class SafeArchiveTest {

    @TempDir Path tmp;

    private static final SafeArchive.Limits WIDE = new SafeArchive.Limits(64L << 20, 10_000, 8L << 20, 98_304, 10_000);

    private File write(String name, byte[] body) throws IOException {
        Path p = tmp.resolve(name);
        Files.write(p, body);
        return p.toFile();
    }

    private File dest() { return tmp.resolve("out").toFile(); }

    @Test
    @DisplayName("형식 판별 — 매직 바이트로 본다(이름이 아니라)")
    void detectsByMagic() throws IOException {
        SosFixtures.Tar t = new SosFixtures.Tar().file("version.txt", "x");
        byte[] tar = t.tar();
        assertEquals(SafeArchive.Format.TAR, SafeArchive.detect(write("a.bin", tar)));
        assertEquals(SafeArchive.Format.GZIP, SafeArchive.detect(write("b.bin", new SosFixtures.Tar().file("a", "x").gz())));
        assertEquals(SafeArchive.Format.XZ, SafeArchive.detect(write("c.bin", new SosFixtures.Tar().file("a", "x").xz())));
        assertEquals(SafeArchive.Format.UNKNOWN, SafeArchive.detect(write("d.tar.xz", "hello, not an archive".getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    @DisplayName("최상위 디렉토리를 떼고 풀며, 트리 안을 가리키는 상대 링크는 되살린다")
    void extractsFilesAndInnerLinks() throws IOException {
        File a = write("s.tar.xz", new SosFixtures.Tar()
                .dir("sos_commands").file("sos_commands/host/uptime", "up 1 day\n")
                .symlink("uptime", "sos_commands/host/uptime")
                .symlink("etc/os-release", "../usr/lib/os-release").file("usr/lib/os-release", "NAME=x\n")
                .xz());
        SafeArchive.Report rep = SafeArchive.extract(a, dest(), WIDE, null);
        assertEquals(SosFixtures.ROOT, rep.root);
        assertEquals(2, rep.files);
        assertEquals(2, rep.links);
        assertEquals("up 1 day\n", Files.readString(dest().toPath().resolve("uptime")));
        assertEquals("NAME=x\n", Files.readString(dest().toPath().resolve("etc/os-release")));
        assertTrue(rep.index.stream().anyMatch(e -> e.path().equals("uptime") && e.type() == SafeArchive.TYPE_LINK));
    }

    @Test
    @DisplayName("경로 탈출 — '..'·절대 경로 엔트리는 건너뛰고 세며, 해제 디렉토리 밖에 아무것도 쓰지 않는다")
    void skipsEscapingNames() throws IOException {
        File a = write("evil.tar", new SosFixtures.Tar()
                .file("ok.txt", "ok")
                .raw(SosFixtures.ROOT + "/../../escaped.txt", "x")
                .raw("/abs/escaped2.txt", "x")
                .raw(SosFixtures.ROOT + "/a/../../../escaped3.txt", "x")
                .tar());
        SafeArchive.Report rep = SafeArchive.extract(a, dest(), WIDE, null);
        assertEquals(1, rep.files);
        assertTrue(rep.skippedInvalid >= 2, "건너뛴 수: " + rep.skippedInvalid);
        assertFalse(Files.exists(tmp.resolve("escaped.txt")));
        assertFalse(Files.exists(tmp.resolve("escaped3.txt")));
        assertFalse(new File("/abs/escaped2.txt").exists());
        try (var s = Files.walk(tmp)) {
            assertTrue(s.noneMatch(p -> p.getFileName().toString().startsWith("escaped")), "어디에도 생기면 안 된다");
        }
    }

    @Test
    @DisplayName("링크 — 절대 경로·루트 밖·링크를 거쳐 밖으로 나가는 대상은 만들지 않는다")
    void skipsOutsideLinks() throws IOException {
        Path secret = tmp.resolve("secret.txt");
        Files.writeString(secret, "TOP");
        File a = write("links.tar", new SosFixtures.Tar()
                .file("d/y/file", "in")
                .symlink("abs", "/etc/passwd")
                .symlink("up", "../../secret.txt")
                .symlink("hop", "d/y/../..")            // 트리 루트를 가리킨다 — 안쪽이라 허용
                .symlink("viaHop", "hop/../secret.txt")  // 링크를 거쳐 밖으로
                .tar());
        SafeArchive.Report rep = SafeArchive.extract(a, dest(), WIDE, null);
        Path out = dest().toPath();
        assertFalse(Files.exists(out.resolve("abs"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(out.resolve("up"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(out.resolve("viaHop"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
        assertTrue(rep.skippedLinks >= 3, "건너뛴 링크: " + rep.skippedLinks);
        // 남은 링크를 따라가도 해제 디렉토리 안이다
        Path root = out.toRealPath();
        try (var s = Files.walk(out)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                if (Files.isSymbolicLink(p)) assertTrue(p.toRealPath().startsWith(root), p + " → " + p.toRealPath());
            }
        }
    }

    @Test
    @DisplayName("장치·FIFO 는 건너뛴다")
    void skipsSpecialFiles() throws IOException {
        File a = write("fifo.tar", new SosFixtures.Tar().file("a", "x").fifo("run/initctl").tar());
        SafeArchive.Report rep = SafeArchive.extract(a, dest(), WIDE, null);
        assertEquals(1, rep.skippedSpecial);
        assertFalse(Files.exists(dest().toPath().resolve("run/initctl")));
    }

    @Test
    @DisplayName("상한 — 파일당 상한은 건너뛰고 기록, 총량·엔트리 상한은 실패")
    void enforcesLimits() throws IOException {
        byte[] big = new byte[300_000];
        File a = write("big.tar.gz", new SosFixtures.Tar().file("small", "x").file("var/log/huge", big).gz());
        SafeArchive.Report rep = SafeArchive.extract(a, dest(), new SafeArchive.Limits(64L << 20, 100, 100_000, 98_304, 100), null);
        assertEquals(1, rep.skippedLarge);
        assertEquals(List.of("var/log/huge"), rep.largeNames);
        assertFalse(Files.exists(dest().toPath().resolve("var/log/huge")));

        File b = write("total.tar.gz", new SosFixtures.Tar().file("a", big).file("b", big).file("c", big).gz());
        assertThrows(SafeArchive.LimitExceededException.class,
                () -> SafeArchive.extract(b, tmp.resolve("o2").toFile(), new SafeArchive.Limits(500_000, 100, 8L << 20, 98_304, 100), null));

        SosFixtures.Tar many = new SosFixtures.Tar();
        for (int i = 0; i < 30; i++) many.file("f" + i, "x");
        File c = write("many.tar", many.tar());
        assertThrows(SafeArchive.LimitExceededException.class,
                () -> SafeArchive.extract(c, tmp.resolve("o3").toFile(), new SafeArchive.Limits(64L << 20, 10, 8L << 20, 98_304, 100), null));
    }

    @Test
    @DisplayName("색인 상한을 넘으면 잘랐다고 표시한다(해제는 계속)")
    void indexIsCapped() throws IOException {
        SosFixtures.Tar many = new SosFixtures.Tar();
        for (int i = 0; i < 20; i++) many.file("f" + i, "x");
        SafeArchive.Report rep = SafeArchive.extract(write("idx.tar", many.tar()), dest(), new SafeArchive.Limits(64L << 20, 1000, 8L << 20, 98_304, 5), null);
        assertEquals(20, rep.files);
        assertEquals(5, rep.index.size());
        assertTrue(rep.indexTruncated);
    }

    @Test
    @DisplayName("xz 메모리 상한 — 상한을 넘는 사전 크기의 아카이브는 OOM 대신 IOException 으로 끝난다")
    void xzMemoryLimit() throws IOException {
        File a = write("m.tar.xz", new SosFixtures.Tar().file("a", "x").xz());   // 기본 프리셋(사전 8MiB)은 1MiB 상한을 넘는다
        assertThrows(IOException.class, () -> SafeArchive.scan(a, 1024, (e, in) -> true));
        List<String> seen = new ArrayList<>();
        SafeArchive.scan(a, 98_304, (e, in) -> seen.add(e.path()));
        assertEquals(List.of("a"), seen);
    }

    @Test
    @DisplayName("readEntry — 풀지 않고 한 조각만 읽는다. 없는 경로는 null")
    void readsOneEntry() throws IOException {
        File a = write("r.tar.xz", new SosFixtures.Tar().file("x/a", "0123456789").file("x/b", "bbbb").xz());
        assertEquals("0123456789", new String(SafeArchive.readEntry(a, 98_304, "x/a", 0, 100), StandardCharsets.UTF_8));
        assertEquals("345", new String(SafeArchive.readEntry(a, 98_304, "x/a", 3, 3), StandardCharsets.UTF_8));
        assertNull(SafeArchive.readEntry(a, 98_304, "x/none", 0, 10));
        assertNull(SafeArchive.readEntry(a, 98_304, "../x/a", 0, 10));
    }

    @Test
    @DisplayName("resolveLink — 링크 대상을 트리 안 경로로 푼다. 밖이면 null")
    void resolvesLinks() {
        assertEquals("sos_commands/memory/free", SafeArchive.resolveLink("free", "sos_commands/memory/free"));
        assertEquals("usr/lib/os-release", SafeArchive.resolveLink("etc/os-release", "../usr/lib/os-release"));
        assertNull(SafeArchive.resolveLink("etc/x", "../../outside"));
        assertNull(SafeArchive.resolveLink("etc/x", "/etc/passwd"));
    }

    @Test
    @DisplayName("이름 검사 — systemd 유닛의 백슬래시 이름은 받아들인다(실제 sosreport 에 800개 넘게 있다)")
    void acceptsBackslashNames() {
        assertEquals("sys/dev-disk-by\\x2did.device", SafeArchive.safeEntryName("sys/dev-disk-by\\x2did.device"));
        assertNull(SafeArchive.safeEntryName("a/../b"));
        assertNull(SafeArchive.safeEntryName("/abs"));
        assertNull(SafeArchive.safeEntryName("a\0b"));
    }

    @Test
    @DisplayName("deleteTree — 링크는 따라가지 않고 링크만 지운다")
    void deleteTreeDoesNotFollowLinks() throws IOException {
        Path keep = Files.createDirectories(tmp.resolve("keep"));
        Files.writeString(keep.resolve("f"), "x");
        Path d = Files.createDirectories(tmp.resolve("victim"));
        Files.createSymbolicLink(d.resolve("link"), keep);
        assertTrue(SafeArchive.deleteTree(d.toFile()));
        assertFalse(Files.exists(d));
        assertTrue(Files.exists(keep.resolve("f")), "링크 대상은 남아야 한다");
    }
}
