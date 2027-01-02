package com.heapdump.analyzer.service;

import com.heapdump.analyzer.config.HeapDumpConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

/**
 * 힙 분석 대기열 (보안 조치 S7-001·S7-013, BACKEND_NOTES.md 함정 159) — 가득 차면 요청 스레드에서 실행하지 않고 거부한다.
 * 분석 슬롯을 시험이 쥐고 있어 MAT 는 뜨지 않는다.
 */
class HeapAnalysisQueueTest {

    @TempDir Path dir;
    private HeapDumpAnalyzerService service;
    private Semaphore slot;

    /** 보낸 내용을 모으는 emitter. */
    static class Recorder extends SseEmitter {
        final StringBuffer sent = new StringBuffer();
        volatile boolean completed;
        @Override public void send(SseEventBuilder b) throws IOException { b.build().forEach(d -> sent.append(d.getData())); }
        @Override public synchronized void complete() { completed = true; }
    }

    @BeforeEach
    void setUp() throws Exception {
        HeapDumpConfig config = Mockito.mock(HeapDumpConfig.class);
        for (String d : List.of("dumpfiles", "data", "tmp")) Files.createDirectories(dir.resolve(d));
        when(config.getHeapDumpDirectory()).thenReturn(dir.toString());
        when(config.getDumpFilesDirectory()).thenReturn(dir.resolve("dumpfiles").toString());
        when(config.getDataDirectory()).thenReturn(dir.resolve("data").toString());
        when(config.getThreadPoolCoreSize()).thenReturn(3);
        when(config.getThreadPoolMaxSize()).thenReturn(5);
        when(config.getThreadPoolQueueCapacity()).thenReturn(12);
        Constructor<?> c = HeapDumpAnalyzerService.class.getConstructors()[0];
        service = (HeapDumpAnalyzerService) c.newInstance(Arrays.stream(c.getParameterTypes())
                .map(t -> t == HeapDumpConfig.class ? config : Mockito.mock(t)).toArray());
        ReflectionTestUtils.invokeMethod(service, "initExecutor");
        slot = (Semaphore) ReflectionTestUtils.getField(service, "analysisSemaphore");
        slot.acquire();   // 다른 분석이 도는 중
    }

    @AfterEach
    void tearDown() {
        ((java.util.concurrent.ExecutorService) ReflectionTestUtils.getField(service, "executor")).shutdownNow();
    }

    private String dump(String name) throws IOException {
        Files.writeString(dir.resolve("dumpfiles").resolve(name), "x");
        return name;
    }

    private static void await(BooleanSupplier ok) throws InterruptedException {
        for (int i = 0; i < 250 && !ok.getAsBoolean(); i++) Thread.sleep(20);
        assertTrue(ok.getAsBoolean());
    }

    @Test
    @DisplayName("가득 찬 뒤의 요청은 바로 거부하고 안내한다 — 요청 스레드가 묶이지 않는다")
    void fullQueueRejectsWithoutBlocking() throws Exception {
        for (int i = 0; i < 17; i++) assertNotNull(service.analyzeWithProgress(dump("f" + i + ".hprof"), new Recorder()), "f" + i);
        assertEquals(17, service.getQueueSize());
        for (int i = 17; i < 60; i++) {
            String name = dump("f" + i + ".hprof");
            Recorder r = new Recorder();
            assertTimeoutPreemptively(Duration.ofSeconds(2), () -> assertNull(service.analyzeWithProgress(name, r)));
            assertTrue(r.completed && r.sent.toString().contains("대기 중인 분석이 많아"), r.sent.toString());
            assertTrue(r.sent.toString().contains("\"notStarted\":true"), "단계 실패로 보이지 않게 구분해 보낸다");
            assertFalse(service.isInProgress(name));
        }
        assertEquals(17, service.getQueueSize());
        assertEquals(17, service.getInProgressFilenames().size());
    }

    @Test
    @DisplayName("없는 파일은 대기열에 넣지 않고 오류로 답한다 — 상태 캐시도 남기지 않는다")
    void missingFileIsNotQueued() {
        for (int i = 0; i < 100; i++) {
            Recorder r = new Recorder();
            String name = "none" + i + ".hprof";
            assertTimeoutPreemptively(Duration.ofSeconds(2), () -> assertNull(service.analyzeWithProgress(name, r)));
            assertTrue(r.completed && r.sent.toString().contains("파일을 찾을 수 없습니다"));
            assertNull(service.getLastProgress(name));
        }
        assertEquals(0, service.getQueueSize());
    }

    @Test
    @DisplayName(".gz 만 있거나 옛 루트에 있는 파일은 분석할 수 있다")
    void findsCompressedAndLegacySource() throws Exception {
        dump("a.hprof.gz");
        Files.writeString(dir.resolve("old.hprof"), "x");
        assertNotNull(service.analyzeWithProgress("a.hprof", new Recorder()));
        assertNotNull(service.analyzeWithProgress("old.hprof", new Recorder()));
    }

    @Test
    @DisplayName("같은 파일을 동시에 20번 요청해도 하나만 등록된다")
    void sameFileOnlyOnce() throws Exception {
        String name = dump("same.hprof");
        CountDownLatch go = new CountDownLatch(1);
        List<Future<?>> started = java.util.Collections.synchronizedList(new ArrayList<>());
        List<Recorder> recs = new ArrayList<>();
        List<Thread> ts = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            Recorder r = new Recorder();
            recs.add(r);
            Thread t = new Thread(() -> {
                try { go.await(); } catch (InterruptedException e) { return; }
                Future<?> f = service.analyzeWithProgress(name, r);
                if (f != null) started.add(f);
            });
            t.start();
            ts.add(t);
        }
        go.countDown();
        for (Thread t : ts) t.join(5000);
        assertEquals(1, started.size());
        assertEquals(1, service.getQueueSize());
        assertEquals(19, recs.stream().filter(r -> r.completed && r.sent.toString().contains("ALREADY_ANALYZING")).count());
    }

    @Test
    @DisplayName("대기 중 취소 — 시작했든 아니든 건수·등록·자리가 돌아오고, 같은 이름의 새 작업은 그대로 남는다")
    void cancelReleasesEverything() throws Exception {
        List<Recorder> recs = new ArrayList<>();
        for (int i = 0; i < 17; i++) { Recorder r = new Recorder(); recs.add(r); service.analyzeWithProgress(dump("c" + i + ".hprof"), r); }
        assertTrue(service.cancelAnalysis("c0.hprof"));    // 슬롯을 기다리던 작업
        assertTrue(service.cancelAnalysis("c5.hprof"));    // 아직 시작하지 않은 작업
        assertTrue(recs.get(5).completed);
        await(() -> service.getQueueSize() == 15 && recs.get(0).completed);
        assertFalse(service.isInProgress("c5.hprof"));
        assertNotNull(service.analyzeWithProgress("c5.hprof", new Recorder()), "취소한 자리를 다시 쓸 수 있어야 한다");

        // 취소한 작업의 뒷정리가 새로 등록된 같은 이름의 작업을 지우지 않는다
        assertTrue(service.cancelAnalysis("c1.hprof"));
        assertNotNull(service.analyzeWithProgress("c1.hprof", new Recorder()));
        await(() -> service.getQueueSize() == 16);
        Thread.sleep(200);
        assertTrue(service.isInProgress("c1.hprof"));
    }

    @Test
    @DisplayName("대기하다 취소된 작업은 돌고 있는 분석의 작업본(tmp)을 지우지 않는다")
    void waitingTaskKeepsOthersWorkingCopy() throws Exception {
        String name = dump("t.hprof");
        Path copy = Files.writeString(dir.resolve("tmp").resolve(name), "working");
        Recorder r = new Recorder();
        service.analyzeWithProgress(name, r);
        await(() -> r.sent.toString().contains("QUEUED"));
        service.cancelAnalysis(name);
        await(() -> r.completed);
        assertTrue(Files.exists(copy));
    }
}
