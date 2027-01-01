package com.heapdump.analyzer.service;

import com.heapdump.analyzer.util.PublicErrors;
import com.heapdump.analyzer.model.SosReportResult;
import com.heapdump.analyzer.util.ProcessTrees;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * xsos(외부 도구)로 풀어 놓은 sosreport 의 요약 텍스트를 얻는다(2026-12-23).
 *
 * <p>출력은 사람이 읽는 텍스트라 <b>파싱하지 않고 그대로 싣는다</b> — 수치·소견은 자체 규칙이 만든다.
 * 도구가 없거나 실패·시간 초과여도 예외를 던지지 않는다. 분석은 xsos 없이도 성공해야 한다.
 *
 * <p>셸을 거치지 않는다(인자 목록). 옵션은 설정에서 오고 {@code -}·영숫자만 허용한다.
 * 대상 경로는 서비스가 만든 임시 디렉토리(UUID)라 {@code -} 로 시작하지 않는다 — 그래도 한 번 더 확인한다(함정 109).
 *
 * <p><b>반드시 격리(bubblewrap) 안에서만 돌린다 (CLAUDE.md 함정 143).</b> xsos 는 sosreport 안의 파일을 그대로 실행한다 —
 * {@code source "$1/etc/os-release"}, {@code eval $(gawk … etc/selinux/config)}. 올린 사람이 그 파일에 명령을 적어 두면
 * 앱 계정(운영은 root)으로 실행된다(xsos 0.7.42 로 재현, 2026-12-23). 그래서 xsos 가 볼 수 있는 것을
 * 읽기 전용 {@code /usr} · 스크립트 · 해제본으로 줄이고, 네트워크·PID·IPC 를 떼고, 권한을 모두 내려놓은 채 실행한다.
 * 격리 도구가 없으면 <b>실행하지 않는다</b>({@code NO_SANDBOX}) — 격리 없이 돌리는 선택지는 두지 않았다.
 */
public final class XsosRunner {

    private static final Logger logger = LoggerFactory.getLogger(XsosRunner.class);
    static final int MAX_OUTPUT = 256 * 1024;

    private XsosRunner() {}

    /** 격리 안에서 스크립트·해제본이 보이는 경로. */
    static final String BOX_SCRIPT = "/xsos", BOX_ROOT = "/sos";

    public static SosReportResult.Xsos run(String xsosPath, String args, File sosRoot, int timeoutSeconds, String bwrapPath) {
        SosReportResult.Xsos x = new SosReportResult.Xsos();
        long t0 = System.currentTimeMillis();
        File bin = xsosPath == null || xsosPath.isBlank() ? null : new File(xsosPath);
        if (bin == null || !bin.isFile()) {
            x.setStatus("MISSING");
            x.setMessage("xsos 가 설치돼 있지 않습니다(" + xsosPath + "). 개요는 자체 분석 결과만 표시합니다.");
            return x;
        }
        String dir = sosRoot.getAbsolutePath();
        if (!dir.startsWith("/") || sosRoot.getName().startsWith("-")) {
            x.setStatus("FAILED");
            x.setMessage("대상 경로가 올바르지 않습니다.");
            return x;
        }
        List<String> opts = parseArgs(args);
        if (opts == null) {
            x.setStatus("FAILED");
            x.setMessage("sosreport.xsos.args 에 허용하지 않는 문자가 있습니다.");
            return x;
        }
        File bwrap = bwrapPath == null || bwrapPath.isBlank() ? null : new File(bwrapPath);
        if (bwrap == null || !bwrap.isFile() || !bwrap.canExecute()) {
            x.setStatus("NO_SANDBOX");
            x.setMessage("격리 도구(bubblewrap)가 없어 xsos 를 실행하지 않았습니다(" + bwrapPath + "). xsos 는 sosreport 안의 파일을 실행하므로 격리 없이는 돌리지 않습니다.");
            logger.warn("[SosReport] action=xsos-skipped reason=NO_SANDBOX bwrap={}", bwrapPath);
            return x;
        }
        List<String> cmd = sandboxCommand(bwrap.getAbsolutePath(), bin.getAbsolutePath(), dir, opts);
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            pb.directory(sosRoot);
            // 앱의 환경변수(암호화 키 등)를 넘기지 않는다 — 격리 안에서도 /proc/self/environ 으로 읽힌다
            pb.environment().clear();
            pb.environment().put("PATH", "/usr/bin:/usr/sbin");
            pb.environment().put("LANG", "C");
            pb.environment().put("LC_ALL", "C");
            pb.environment().put("TERM", "dumb");
            pb.redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null")));
            p = pb.start();
            final Process proc = p;
            byte[][] out = new byte[1][];
            boolean[] over = new boolean[1];
            Thread reader = new Thread(() -> {
                try (InputStream in = proc.getInputStream()) {
                    out[0] = in.readNBytes(MAX_OUTPUT);
                    // 상한을 넘은 출력은 버린다 — 읽지 않으면 도구가 파이프에 막혀 끝나지 않는다
                    byte[] sink = new byte[8192];
                    while (in.read(sink) != -1) over[0] = true;
                } catch (IOException e) {
                    logger.debug("[SosReport] xsos 출력 읽기 종료: {}", e.getMessage());
                }
            }, "xsos-reader");
            reader.setDaemon(true);
            reader.start();
            boolean finished = p.waitFor(Math.max(5, timeoutSeconds), TimeUnit.SECONDS);
            if (!finished) {
                ProcessTrees.destroyTree(p, logger, "xsos-timeout");
                ProcessTrees.joinQuietly(reader, 3000);
                x.setStatus("TIMEOUT");
                x.setMessage("xsos 가 " + timeoutSeconds + "초 안에 끝나지 않았습니다.");
                return x;
            }
            ProcessTrees.joinQuietly(reader, 5000);
            String text = out[0] == null ? "" : stripAnsi(new String(out[0], StandardCharsets.UTF_8));
            int exit = p.exitValue();
            if (exit != 0 && text.isBlank()) {
                x.setStatus("FAILED");
                x.setMessage("xsos 가 종료 코드 " + exit + " 로 끝났습니다.");
                return x;
            }
            x.setStatus("OK");
            x.setText(text);
            if (over[0]) x.setTruncated(true);
            if (exit != 0) x.setMessage("종료 코드 " + exit);
            return x;
        } catch (IOException e) {
            x.setStatus("FAILED");
            x.setMessage(PublicErrors.text(logger, "xsos 를 실행하지 못했습니다", e));
            return x;
        } catch (InterruptedException e) {
            if (p != null) ProcessTrees.destroyTree(p, logger, "xsos-interrupted");
            Thread.currentThread().interrupt();   // 취소 — 호출자가 인터럽트를 보고 분석을 끝낸다
            x.setStatus("FAILED");
            x.setMessage("취소되었습니다.");
            return x;
        } finally {
            x.setElapsedMs(System.currentTimeMillis() - t0);
        }
    }

    /**
     * 격리 실행 명령. 안에서 보이는 것: 읽기 전용 {@code /usr}(+ {@code /bin} 등 링크, {@code /etc/alternatives}),
     * 새 {@code /proc}·{@code /dev}·빈 {@code /tmp}, 스크립트({@code /xsos}), 해제본({@code /sos}) — 모두 읽기 전용.
     * 앱의 설정·키·덤프·홈 디렉토리는 보이지 않는다. 네트워크·PID·IPC·UTS·cgroup 네임스페이스를 떼고({@code --unshare-all}),
     * 권한을 모두 버리고({@code --cap-drop ALL}), nobody(65534)로 돈다. 부모가 죽으면 같이 죽는다.
     * ⚠ bubblewrap 0.4(RHEL 8)에는 {@code --clearenv} 가 없다 — 환경은 호출 쪽 {@code ProcessBuilder} 에서 비운다.
     */
    static List<String> sandboxCommand(String bwrap, String script, String sosRoot, List<String> opts) {
        List<String> c = new ArrayList<>(List.of(bwrap,
                "--unshare-all", "--die-with-parent", "--new-session", "--cap-drop", "ALL",
                "--ro-bind", "/usr", "/usr",
                "--symlink", "usr/bin", "/bin", "--symlink", "usr/sbin", "/sbin",
                "--symlink", "usr/lib", "/lib", "--symlink", "usr/lib64", "/lib64",
                "--ro-bind-try", "/etc/alternatives", "/etc/alternatives",
                "--proc", "/proc", "--dev", "/dev", "--tmpfs", "/tmp",
                "--ro-bind", script, BOX_SCRIPT,
                "--ro-bind", sosRoot, BOX_ROOT,
                "--chdir", BOX_ROOT,
                "--uid", "65534", "--gid", "65534",
                "/usr/bin/bash", BOX_SCRIPT));
        c.addAll(opts);
        c.add("--");
        c.add(BOX_ROOT);
        return c;
    }

    /** 옵션 문자열 → 인자 목록. 허용하지 않는 문자가 있으면 null. */
    static List<String> parseArgs(String args) {
        List<String> out = new ArrayList<>();
        if (args == null || args.isBlank()) return out;
        for (String a : args.trim().split("\\s+")) {
            if (!a.matches("-{1,2}[A-Za-z0-9][A-Za-z0-9=_-]{0,40}")) return null;
            out.add(a);
        }
        return out.size() > 20 ? null : out;
    }

    /** ANSI 색 코드·제어 문자 제거. */
    static String stripAnsi(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        int i = 0, n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (c == 0x1B) {
                i++;
                if (i < n && s.charAt(i) == '[') {
                    i++;
                    while (i < n && !Character.isLetter(s.charAt(i))) i++;
                    i++;
                } else if (i < n && s.charAt(i) == '(') {
                    i += 2;
                }
                continue;
            }
            if (c == '\r' || (c < 0x20 && c != '\n' && c != '\t') || c == 0x7F) { i++; continue; }
            sb.append(c);
            i++;
        }
        return sb.toString();
    }
}
