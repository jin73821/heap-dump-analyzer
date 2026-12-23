package com.heapdump.analyzer.service;

import com.heapdump.analyzer.util.AtomicFiles;
import com.heapdump.analyzer.util.PropertiesLines;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 설정 파일을 통째로 바꿔 쓰고, 깨졌으면 마지막 저장본으로 되돌린다 (보안 조치 S6-003, BACKEND_NOTES.md 함정 133). */
class SettingsFileTest {

    @TempDir Path dir;
    private final ObjectMapper mapper = new ObjectMapper();

    private File settings() { return dir.resolve("settings.json").toFile(); }

    private long tempFiles() throws IOException {
        try (var s = Files.list(dir)) { return s.filter(p -> p.toString().endsWith(".tmp")).count(); }
    }

    @Test
    @DisplayName("저장하면 같은 내용의 사본이 생기고 임시 파일은 남지 않는다")
    void writeKeepsBackup() throws Exception {
        SettingsFile.write(settings(), Map.of("twoFactorMode", "otp"), mapper);
        assertEquals("otp", SettingsFile.read(settings().toPath(), mapper).get("twoFactorMode"));
        assertArrayEquals(Files.readAllBytes(settings().toPath()), Files.readAllBytes(SettingsFile.backupOf(settings())));
        assertEquals(0, tempFiles());
    }

    @Test
    @DisplayName("비었거나 깨졌거나 빈 객체면 기본값이 아니라 마지막 저장본으로 되돌리고, 깨진 파일은 .corrupted 로 남긴다")
    void recoversFromBackup() throws Exception {
        for (String broken : new String[]{"", "{\"twoFactorMode\" : \"ot", "{}", "null"}) {
            SettingsFile.write(settings(), Map.of("twoFactorMode", "otp"), mapper);
            Files.writeString(settings().toPath(), broken);
            assertNull(SettingsFile.read(settings().toPath(), mapper), broken);
            assertEquals("otp", SettingsFile.recover(settings(), mapper).get("twoFactorMode"), broken);
            assertEquals("otp", SettingsFile.read(settings().toPath(), mapper).get("twoFactorMode"), "파일도 되돌려야 다음 기동이 정상이다");
            assertEquals(broken, Files.readString(dir.resolve("settings.json.corrupted")));
        }
    }

    @Test
    @DisplayName("사본이 없거나 사본도 깨졌으면 null — 깨진 원본을 지우지는 않는다")
    void noUsableBackup() throws Exception {
        Files.writeString(settings().toPath(), "{");
        assertNull(SettingsFile.recover(settings(), mapper));
        Files.writeString(SettingsFile.backupOf(settings()), "{");
        assertNull(SettingsFile.recover(settings(), mapper));
        assertTrue(settings().exists());
    }

    @Test
    @DisplayName("사본이 없던 서버는 처음 기동할 때 만들고, 있으면 덮지 않는다")
    void ensureBackup() throws Exception {
        Files.writeString(settings().toPath(), "{\"a\":1}");
        SettingsFile.ensureBackup(settings());
        Files.writeString(settings().toPath(), "{\"a\":2}");
        SettingsFile.ensureBackup(settings());
        assertEquals("{\"a\":1}", Files.readString(SettingsFile.backupOf(settings())));
    }

    @Test
    @DisplayName("권한을 유지하고, 심볼릭 링크는 링크를 남긴 채 가리키는 파일을 바꾼다")
    void keepsPermissionsAndLinks() throws Exception {
        Path real = Files.writeString(dir.resolve("real.properties"), "a=1\n");
        Files.setPosixFilePermissions(real, PosixFilePermissions.fromString("rw-r-----"));
        Path link = Files.createSymbolicLink(dir.resolve("link.properties"), real);
        PropertiesLines.updateFile(link, Map.of("a", "2"));
        assertTrue(Files.isSymbolicLink(link));
        assertEquals("a=2\n", Files.readString(real));
        assertEquals("rw-r-----", PosixFilePermissions.toString(Files.getPosixFilePermissions(real)));
    }

    @Test
    @DisplayName("쓰지 못하면 던지고 원본은 그대로다")
    void failureLeavesOriginal() throws Exception {
        Path target = Files.createDirectory(dir.resolve("settings.json"));   // 이름 바꾸기가 실패하는 대상
        Files.writeString(target.resolve("x"), "keep");
        assertThrows(IOException.class, () -> AtomicFiles.write(target, new byte[]{1}));
        assertEquals("keep", Files.readString(target.resolve("x")));
        assertEquals(0, tempFiles());
    }

    @Test
    @DisplayName("쓰다가 공간이 끊겨도 원본이 잘리지 않는다 — ulimit 으로 1KB 넘는 쓰기를 막은 별도 JVM")
    void diskFullKeepsOriginal() throws Exception {
        String original = "{\"pad\":\"" + "x".repeat(4000) + "\"}";
        Files.writeString(settings().toPath(), original);
        Process p = new ProcessBuilder("bash", "-c",
                "trap '' XFSZ; ulimit -f 1; exec \"$0\" -Xshare:auto -XX:-UsePerfData -cp \"$1\" \"$2\" \"$3\"",
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                System.getProperty("java.class.path"), Writer.class.getName(), settings().getAbsolutePath())
                .redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(60, TimeUnit.SECONDS));
        assertTrue(out.contains("WRITE-FAILED"), out);
        assertEquals(original, Files.readString(settings().toPath()));
        assertEquals(0, tempFiles());
    }

    /** {@link #diskFullKeepsOriginal} 의 자식 JVM. */
    public static final class Writer {
        public static void main(String[] a) {
            try {
                AtomicFiles.write(Path.of(a[0]), new byte[6000]);
                System.out.println("WRITTEN");
            } catch (IOException e) {
                System.out.println("WRITE-FAILED " + e);
            }
        }
    }

    @Test
    @DisplayName("동시에 저장해도 서로의 변경을 지우지 않는다")
    void concurrentUpdates() throws Exception {
        Path f = dir.resolve("app.properties");
        Files.write(f, java.util.stream.IntStream.range(0, 20).mapToObj(i -> "k" + i + ".v=0").toList());
        java.util.stream.IntStream.range(0, 20).parallel().forEach(i -> {
            try { PropertiesLines.updateFile(f, Map.of("k" + i + ".v", "1")); }
            catch (IOException e) { throw new java.io.UncheckedIOException(e); }
        });
        List<String> lines = Files.readAllLines(f);
        assertEquals(20, lines.size());
        assertFalse(lines.stream().anyMatch(l -> l.endsWith("=0")), lines.toString());
    }
}
