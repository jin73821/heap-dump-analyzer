package com.heapdump.analyzer.util;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 저장소로 옮기기는 동시에 해도 먼저 온 파일을 덮어쓰지 않는다 (2026-12-23, v2.8.1). */
class StoreFilesTest {

    @TempDir Path tmp;

    private static boolean move(CyclicBarrier gate, Path src, Path target) throws Exception {
        gate.await(5, TimeUnit.SECONDS);
        try {
            StoreFiles.moveNoReplace(src, target);
            return true;
        } catch (FileAlreadyExistsException e) {
            return false;
        }
    }

    /** 같은 이름으로 동시에 옮기기를 되풀이한다 — 매번 정확히 하나만 이기고, 진 쪽 원본은 남아야 한다. */
    private void race(Path sourceDir, int rounds) throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("store"));
        Path target = dir.resolve("same.log");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < rounds; i++) {
                Files.deleteIfExists(target);
                Path a = Files.writeString(sourceDir.resolve("a"), "A"), b = Files.writeString(sourceDir.resolve("b"), "B");
                CyclicBarrier gate = new CyclicBarrier(2);
                Callable<Boolean> ta = () -> move(gate, a, target), tb = () -> move(gate, b, target);
                Future<Boolean> fa = pool.submit(ta), fb = pool.submit(tb);
                boolean wa = fa.get(10, TimeUnit.SECONDS), wb = fb.get(10, TimeUnit.SECONDS);
                assertTrue(wa ^ wb, i + "회차: 정확히 하나만 성공해야 한다 (A=" + wa + ", B=" + wb + ")");
                assertEquals(wa ? "A" : "B", Files.readString(target), "이긴 쪽 내용이 남아야 한다");
                assertTrue(Files.exists(wa ? b : a) && !Files.exists(wa ? a : b), "진 쪽 원본은 남고 이긴 쪽은 옮겨진다");
            }
            try (var s = Files.list(dir)) { assertEquals(1, s.count(), "숨김 임시 파일이 남았다"); }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("같은 파일시스템 — 동시 이동 500회 모두 하나만 성공")
    void sameFilesystem() throws Exception {
        race(Files.createDirectories(tmp.resolve("in")), 500);
    }

    @Test
    @DisplayName("다른 파일시스템(원격 전송의 /tmp) — 동시 이동 200회 모두 하나만 성공")
    void otherFilesystem() throws Exception {
        Path shm = Path.of("/dev/shm");
        Assumptions.assumeTrue(Files.isWritable(shm) && !Files.getFileStore(shm).equals(Files.getFileStore(tmp)), "다른 파일시스템이 없다");
        Path in = Files.createTempDirectory(shm, "storefiles");
        try {
            race(in, 200);
        } finally {
            try (var s = Files.list(in)) { for (Path p : s.toList()) Files.delete(p); }
            Files.delete(in);
        }
    }

    @Test
    @DisplayName("기동 정리는 옮기다 만 숨김 파일만 지운다")
    void sweepOnlyStaged() throws Exception {
        Files.writeString(tmp.resolve(".incoming-x.part"), "x");
        Files.writeString(tmp.resolve("keep.part"), "x");
        Files.writeString(tmp.resolve(".hidden"), "x");
        assertEquals(1, StoreFiles.sweepStaged(tmp.toFile()));
        assertTrue(Files.exists(tmp.resolve("keep.part")) && Files.exists(tmp.resolve(".hidden")));
        assertEquals(0, StoreFiles.sweepStaged(tmp.resolve("none").toFile()), "없는 디렉토리");
    }
}
