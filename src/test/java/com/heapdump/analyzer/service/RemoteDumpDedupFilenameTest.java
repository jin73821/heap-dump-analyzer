package com.heapdump.analyzer.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 같은 이름이 있을 때의 새 이름 규칙(2026-12-23, v2.8.1) — 업로드와 원격 전송이 같은 {@code UniqueNames} 를 쓴다.
 * 이름_yyyyMMddHHmmss.확장자, 같은 초에 또 겹치면 카운터.
 */
class RemoteDumpDedupFilenameTest {

    private static final LocalDateTime T = LocalDateTime.of(2026, 7, 17, 14, 30, 45);

    private void touch(File dir, String name) throws Exception {
        Files.writeString(new File(dir, name).toPath(), "x", StandardCharsets.UTF_8);
    }

    private static String dedup(Path dir, String name) {
        return RemoteDumpService.dedupFilename(name, T, n -> new File(dir.toFile(), n).exists());
    }

    @Test
    @DisplayName("충돌 시 확장자 앞에 _yyyyMMddHHmmss 삽입")
    void insertsTimestampBeforeExtension(@TempDir Path tmp) {
        assertEquals("crash_demo_20260717143045.core", dedup(tmp, "crash_demo.core"));
    }

    @Test
    @DisplayName("같은 초까지 충돌하면 카운터")
    void fallsBackToCounterOnSameSecondCollision(@TempDir Path tmp) throws Exception {
        touch(tmp.toFile(), "crash_demo_20260717143045.core");
        assertEquals("crash_demo_20260717143045_2.core", dedup(tmp, "crash_demo.core"));
        touch(tmp.toFile(), "crash_demo_20260717143045_2.core");
        assertEquals("crash_demo_20260717143045_3.core", dedup(tmp, "crash_demo.core"));
    }

    @Test
    @DisplayName("확장자 묶음(.hprof.gz·.tar.xz·.log.3)은 쪼개지 않는다 — 쪼개면 유형 판별·확장자 검사에 걸린다")
    void keepsCompoundExtension(@TempDir Path tmp) {
        assertEquals("app_20260717143045.hprof.gz", dedup(tmp, "app.hprof.gz"));
        assertEquals("sosreport-web01-2026_20260717143045.tar.xz", dedup(tmp, "sosreport-web01-2026.tar.xz"));
        assertEquals("gc_20260717143045.log.3", dedup(tmp, "gc.log.3"));
        assertEquals("gc_20260717143045.log.1.current", dedup(tmp, "gc.log.1.current"));
        assertEquals("gc_20260717143045.log.gz", dedup(tmp, "gc.log.gz"));
        assertEquals("core.java.12345_20260717143045", dedup(tmp, "core.java.12345"), "커널 코어의 끝 숫자는 pid 다");
        assertEquals("core.77_20260717143045", dedup(tmp, "core.77"), "core. 으로 시작해야 업로드 자동 분류가 코어로 본다");
    }

    @Test
    @DisplayName("확장자 없는 파일은 이름 끝에, 앞자리 점은 확장자로 보지 않는다")
    void extensionless(@TempDir Path tmp) {
        assertEquals("myapp_20260717143045", dedup(tmp, "myapp"));
        assertEquals(".core_20260717143045", dedup(tmp, ".core"));
    }

    @Test
    @DisplayName("긴 이름은 앞부분을 줄여 255바이트 안에 맞춘다 — 시각·확장자는 지킨다")
    void longNameFitsFilesystemLimit(@TempDir Path tmp) throws Exception {
        String n = dedup(tmp, "가".repeat(82) + ".hprof.gz");
        assertTrue(n.endsWith("_20260717143045.hprof.gz"), n);
        assertTrue(n.getBytes(StandardCharsets.UTF_8).length <= 255);
        touch(tmp.toFile(), n);
    }
}
