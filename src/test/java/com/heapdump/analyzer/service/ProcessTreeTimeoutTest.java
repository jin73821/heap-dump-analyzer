package com.heapdump.analyzer.service;

import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.repository.AnalysisHistoryRepository;
import com.heapdump.analyzer.repository.DumpTransferLogRepository;
import com.heapdump.analyzer.repository.TargetServerRepository;
import com.heapdump.analyzer.util.ProcessTrees;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * 보안 조치 S4-006 (2026-12-18) — 시간 초과가 <b>자식까지</b> 닿는다.
 *
 * <p>앱이 띄우는 프로세스는 감싸는 셸이다({@code sh ParseHeapDump.sh → java}, {@code runuser/bash → ssh·scp}). 종전엔 부모만
 * {@code destroyForcibly()} 해서 자식이 init 아래 고아로 남았고, 힙 분석은 시간 제한 없는 {@code reader.join()} 때문에 제한 자체가
 * 동작하지 않았다. 여기서는 실제 {@code sh} 가 {@code sleep} 을 자식으로 띄우는 같은 구조를 만들어 확인한다
 * ({@code sleep 177; :} — 뒤에 명령이 있으므로 셸이 exec 하지 않고 자식으로 띄운다).
 */
@EnabledOnOs({OS.LINUX})
class ProcessTreeTimeoutTest {

    /** 시험이 띄운 sleep 들 — 실패해도 PID 로 정리한다(pkill 금지: 자기 셸까지 죽인다). */
    private final List<ProcessHandle> spawned = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (ProcessHandle h : spawned) if (h.isAlive()) h.destroyForcibly();
    }

    private Process startShellWithChild(String script) throws IOException {
        return new ProcessBuilder("sh", "-c", script).start();
    }

    /** 부모의 자식(sleep)이 뜰 때까지 기다려 그 핸들을 돌려준다. */
    private ProcessHandle awaitChild(Process parent) throws InterruptedException {
        long until = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < until) {
            Optional<ProcessHandle> kid = parent.descendants().findFirst();
            if (kid.isPresent()) { spawned.add(kid.get()); return kid.get(); }
            Thread.sleep(20);
        }
        fail("자식 프로세스가 뜨지 않았다");
        return null;
    }

    private static boolean diesWithin(ProcessHandle h, long millis) throws InterruptedException {
        long until = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < until) {
            if (!h.isAlive()) return true;
            Thread.sleep(20);
        }
        return !h.isAlive();
    }

    @Test
    @DisplayName("대조: 부모만 죽이면 자식이 고아로 남는다(종전 동작)")
    void parentOnlyKillLeavesOrphan() throws Exception {
        Process sh = startShellWithChild("sleep 177; :");
        ProcessHandle child = awaitChild(sh);
        sh.destroyForcibly();
        sh.waitFor(3, TimeUnit.SECONDS);
        assertFalse(diesWithin(child, 500), "대조군 — 부모만 죽이면 자식은 살아 있어야 방법이 맞다");
        assertTrue(sh.descendants().findAny().isEmpty(), "부모가 죽은 뒤에는 descendants() 로 찾을 수 없다");
    }

    @Test
    @DisplayName("destroyTree 는 자식부터 죽인다 — 셸 아래 sleep 이 남지 않는다")
    void destroyTreeKillsChildren() throws Exception {
        Process sh = startShellWithChild("sleep 177; :");
        ProcessHandle child = awaitChild(sh);
        long n = ProcessTrees.destroyTree(sh, LoggerFactory.getLogger(getClass()), "test");
        assertEquals(1, n);
        assertTrue(diesWithin(child, 3000), "자식 sleep 이 죽어야 한다");
        assertTrue(ProcessTrees.awaitExit(sh, 3, TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("MAT 대기: 자식이 표준 출력을 쥐고 있어도 제한 시간에 끝나고 자식까지 죽인다(종전엔 무제한 join 으로 멈췄다)")
    void matWaitHonoursTimeoutAndKillsTree() throws Exception {
        // ParseHeapDump.sh 와 같은 구조 — sh 가 오래 도는 자식을 띄우고, 자식이 표준 출력 파이프를 쥐고 있다
        Process sh = startShellWithChild("echo start; sleep 177; echo done");
        ProcessHandle child = awaitChild(sh);
        StringBuilder out = new StringBuilder();
        Thread reader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(sh.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) out.append(line).append('\n');
            } catch (IOException e) {
                LoggerFactory.getLogger(getClass()).debug("reader ended: {}", e.toString());
            }
        });
        reader.setDaemon(true);
        reader.start();

        long t0 = System.currentTimeMillis();
        boolean finished = HeapDumpAnalyzerService.awaitMatProcess(sh, reader, 700, 5000, "test");
        long took = System.currentTimeMillis() - t0;

        assertFalse(finished, "시간 초과로 보고해야 한다");
        assertTrue(took < 10_000, "제한(0.7초) 뒤 곧 돌아와야 한다 — 실제 " + took + "ms");
        assertTrue(diesWithin(child, 3000), "MAT 본체에 해당하는 자식이 죽어야 한다");
        assertFalse(sh.isAlive());
        assertFalse(reader.isAlive(), "파이프를 쥔 자식이 죽었으니 리더도 끝나야 한다");
        assertTrue(out.toString().startsWith("start"));
    }

    @Test
    @DisplayName("MAT 대기: 정상 종료면 출력 전부를 읽고 true")
    void matWaitNormalExit() throws Exception {
        Process sh = startShellWithChild("echo a; echo b");
        StringBuilder out = new StringBuilder();
        Thread reader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(sh.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) out.append(line).append('\n');
            } catch (IOException e) {
                LoggerFactory.getLogger(getClass()).debug("reader ended: {}", e.toString());
            }
        });
        reader.start();
        assertTrue(HeapDumpAnalyzerService.awaitMatProcess(sh, reader, 10_000, 5000, "test"));
        assertEquals("a\nb\n", out.toString());
    }

    @Test
    @DisplayName("원격 명령 실행기: 시간 초과면 bash 아래 자식(ssh·scp 자리)까지 죽이고 예외")
    void remoteExecuteCommandKillsTreeOnTimeout() throws Exception {
        RemoteDumpService svc = new RemoteDumpService(mock(TargetServerRepository.class),
                mock(DumpTransferLogRepository.class), mock(AnalysisHistoryRepository.class), mock(HeapDumpConfig.class));
        Path pidFile = Files.createTempFile("s4-006-", ".pid");
        try {
            // 자식 sleep 의 PID 를 파일로 남긴다 — 실행기가 끝난 뒤 그 PID 가 살아 있는지 본다
            String script = "sleep 177 & echo $! > '" + pidFile + "'; wait; :";
            RuntimeException e = assertThrows(RuntimeException.class,
                    () -> svc.executeCommand(new String[]{"bash", "-c", script}, 1));
            assertTrue(e.getMessage().contains("초 안에 끝나지 않았습니다"), e.getMessage());
            long pid = Long.parseLong(Files.readString(pidFile).trim());
            Optional<ProcessHandle> h = ProcessHandle.of(pid);
            h.ifPresent(spawned::add);
            assertTrue(h.isEmpty() || diesWithin(h.get(), 3000), "bash 아래 자식이 고아로 남으면 안 된다 (pid=" + pid + ")");
        } finally {
            Files.deleteIfExists(pidFile);
        }
    }

    @Test
    @DisplayName("원격 명령 실행기: 정상 명령은 그대로 결과를 돌려준다")
    void remoteExecuteCommandNormal() throws Exception {
        RemoteDumpService svc = new RemoteDumpService(mock(TargetServerRepository.class),
                mock(DumpTransferLogRepository.class), mock(AnalysisHistoryRepository.class), mock(HeapDumpConfig.class));
        RemoteDumpService.ProcessResult r = svc.executeCommand(new String[]{"bash", "-c", "echo ok; echo err >&2; exit 3"}, 10);
        assertEquals(3, r.exitCode);
        assertEquals("ok\n", r.stdout);
        assertEquals("err", r.stderr.trim());
    }

    @Test
    @DisplayName("ssh·scp 공통 옵션에 연결 유지 확인이 있다 — 멈춘 연결의 ssh 가 끝없이 남지 않는다")
    void sshKeepAliveOptions() {
        assertTrue(RemoteDumpService.SSH_COMMON_OPTS.contains("-o ServerAliveInterval=15"));
        assertTrue(RemoteDumpService.SSH_COMMON_OPTS.contains("-o ServerAliveCountMax=4"));
    }
}
