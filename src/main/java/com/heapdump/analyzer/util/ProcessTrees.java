package com.heapdump.analyzer.util;

import org.slf4j.Logger;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * 외부 프로세스를 <b>자식부터</b> 종료하는 공용 도구 (보안 조사 S4-006, 2026-12-18).
 *
 * <p>앱이 띄우는 프로세스는 대개 감싸는 프로세스다 — {@code sh ParseHeapDump.sh → java}(MAT),
 * {@code runuser -l → bash → ssh·scp}(원격). 부모({@code Process})만 {@code destroyForcibly()} 하면
 * 자식은 init 아래로 옮겨 가 계속 돈다. 그 순간부터는 {@code Process.descendants()} 로도 찾을 수 없으므로
 * <b>부모를 죽이기 전에</b> 자손을 모아 먼저 죽여야 한다. 시간 초과 경로가 부모만 죽여 MAT(-Xmx2048m)·scp 가
 * 고아로 남았다.
 *
 * <p>두 번 훑는다 — 첫 열거와 종료 사이에 감싸는 셸이 새 자식을 띄울 수 있다(예: {@code sh} 가 막 {@code java} 를
 * 띄우는 순간). 부모가 살아 있는 동안 다시 열거하면 그 자식도 잡힌다.
 */
public final class ProcessTrees {

    private ProcessTrees() {}

    /**
     * 자손을 모두 강제 종료한 뒤 부모를 강제 종료한다. 예외를 던지지 않는다(정리 경로에서 원래 예외를 가리지 않도록).
     *
     * @param log 호출한 쪽 로거 — 로그 접두를 호출자 영역으로 남긴다
     * @param ctx 로그에 남길 상황(예: {@code "mat-cli-timeout"})
     * @return 종료를 시도한 자손 수
     */
    public static long destroyTree(Process p, Logger log, String ctx) {
        if (p == null) return 0;
        long killed = 0;
        for (int pass = 0; pass < 2; pass++) {
            List<ProcessHandle> kids;
            try {
                kids = p.descendants().collect(Collectors.toList());
            } catch (Exception e) {
                log.warn("[Process] 자손 열거 실패 ({}, pid={}): {}", ctx, pidOf(p), e.toString());
                break;   // 부모라도 종료는 계속한다
            }
            if (kids.isEmpty()) break;
            for (ProcessHandle h : kids) {
                try {
                    if (h.isAlive()) { h.destroyForcibly(); killed++; }
                } catch (Exception e) {
                    log.warn("[Process] 자손 종료 실패 ({}, pid={}): {}", ctx, h.pid(), e.toString());
                }
            }
        }
        try {
            p.destroyForcibly();
        } catch (Exception e) {
            log.error("[Process] 부모 종료 실패 ({}, pid={}): {}", ctx, pidOf(p), e.toString());
        }
        return killed;
    }

    /** 종료를 기다린다(상한 있음). 인터럽트되면 플래그를 되살리고 현재 생존 여부로 답한다. true = 끝남. */
    public static boolean awaitExit(Process p, long timeout, TimeUnit unit) {
        if (p == null) return true;
        try {
            return p.waitFor(timeout, unit);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return !p.isAlive();
        }
    }

    /** 스레드가 끝나기를 상한까지 기다린다. 인터럽트되면 플래그를 되살린다. true = 끝남. */
    public static boolean joinQuietly(Thread t, long millis) {
        if (t == null) return true;
        try {
            t.join(millis);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        return !t.isAlive();
    }

    private static String pidOf(Process p) {
        try { return String.valueOf(p.pid()); }
        catch (Exception e) { return "?"; }
    }
}
