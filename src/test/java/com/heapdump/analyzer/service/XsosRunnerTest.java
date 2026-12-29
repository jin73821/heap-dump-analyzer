package com.heapdump.analyzer.service;

import com.heapdump.analyzer.model.SosReportResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** xsos 실행기 — 도구가 없거나 실패·지연돼도 예외 없이 상태만 돌려준다(분석은 계속된다). 가짜 스크립트로 확인한다. */
class XsosRunnerTest {

    @TempDir Path tmp;

    private String script(String body) throws IOException {
        Path p = tmp.resolve("fake-xsos-" + System.nanoTime());
        Files.writeString(p, "#!/bin/bash\n" + body + "\n");
        return p.toString();
    }

    private File root() throws IOException { return Files.createDirectories(tmp.resolve("sos-root")).toFile(); }

    private static final String BWRAP = "/usr/bin/bwrap";

    /** 격리 도구가 실제로 동작하는 호스트에서만 실행 테스트를 돈다(컨테이너 CI 는 사용자 네임스페이스가 막혀 있을 수 있다). */
    private static boolean sandboxWorks() {
        try {
            Process p = new ProcessBuilder(BWRAP, "--unshare-all", "--ro-bind", "/usr", "/usr", "--symlink", "usr/bin", "/bin",
                    "--symlink", "usr/lib64", "/lib64", "/usr/bin/true").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    @org.junit.jupiter.api.BeforeEach
    void needsSandbox(org.junit.jupiter.api.TestInfo info) {
        if (info.getTags().contains("sandbox")) org.junit.jupiter.api.Assumptions.assumeTrue(sandboxWorks(), "bubblewrap 을 쓸 수 없는 환경");
    }

    @Test
    @DisplayName("없으면 MISSING")
    void missing() throws IOException {
        SosReportResult.Xsos x = XsosRunner.run(tmp.resolve("nope").toString(), "", root(), 5, BWRAP);
        assertEquals("MISSING", x.getStatus());
        assertNull(x.getText());
        assertEquals("MISSING", XsosRunner.run(null, "", root(), 5, BWRAP).getStatus());
    }

    @Test
    @DisplayName("성공 — 출력에서 ANSI 색 코드를 지우고, 인자 뒤에 대상 디렉토리를 넘긴다")
    @org.junit.jupiter.api.Tag("sandbox")
    void okStripsAnsi() throws IOException {
        File root = root();
        SosReportResult.Xsos x = XsosRunner.run(script("printf '\\033[1;31mOS\\033[0m args=%s\\n' \"$*\""), "--os -m", root, 10, BWRAP);
        assertEquals("OK", x.getStatus(), x.getMessage());
        assertEquals("OS args=--os -m -- /sos", x.getText().trim(), "옵션 뒤 -- 로 끊고, 대상은 격리 안의 고정 경로다");
        assertNotNull(x.getElapsedMs());
    }

    @Test
    @DisplayName("출력 없이 실패하면 FAILED, 출력이 있으면 OK + 종료 코드 안내")
    @org.junit.jupiter.api.Tag("sandbox")
    void failure() throws IOException {
        assertEquals("FAILED", XsosRunner.run(script("exit 3"), "", root(), 10, BWRAP).getStatus());
        SosReportResult.Xsos x = XsosRunner.run(script("echo partial; exit 2"), "", root(), 10, BWRAP);
        assertEquals("OK", x.getStatus());
        assertTrue(x.getMessage().contains("2"));
    }

    @Test
    @DisplayName("시간 초과 — 프로세스를 끝내고 TIMEOUT")
    @org.junit.jupiter.api.Tag("sandbox")
    void timeout() throws IOException {
        long t0 = System.currentTimeMillis();
        SosReportResult.Xsos x = XsosRunner.run(script("sleep 60"), "", root(), 1, BWRAP);   // 하한 5초로 올려 쓴다
        assertEquals("TIMEOUT", x.getStatus());
        assertTrue(System.currentTimeMillis() - t0 < 20_000, "제한 시간 근처에서 끝나야 한다");
    }

    @Test
    @DisplayName("출력 상한 — 넘친 출력은 버리고 잘렸다고 표시한다(도구가 파이프에 막히지 않는다)")
    @org.junit.jupiter.api.Tag("sandbox")
    void outputCap() throws IOException {
        SosReportResult.Xsos x = XsosRunner.run(script("head -c 600000 /dev/zero | tr '\\0' 'a'"), "", root(), 20, BWRAP);
        assertEquals("OK", x.getStatus(), x.getMessage());
        assertEquals(XsosRunner.MAX_OUTPUT, x.getText().length());
        assertEquals(Boolean.TRUE, x.getTruncated());
    }

    @Test
    @DisplayName("인자 — 옵션 모양만 받는다(셸 문자·경로·값 주입 거부)")
    void argsAreOptionShaped() throws IOException {
        assertEquals(List.of("--os", "-m", "--net"), XsosRunner.parseArgs(" --os  -m --net "));
        assertEquals(List.of(), XsosRunner.parseArgs(null));
        assertEquals(List.of(), XsosRunner.parseArgs("  "));
        for (String bad : List.of("--os; rm -rf /", "/etc/passwd", "--x=$(id)", "-m `id`", "--out=/tmp/x", "os")) {
            assertNull(XsosRunner.parseArgs(bad), bad);
        }
        assertEquals("FAILED", XsosRunner.run(script("echo should-not-run"), "--os; id", root(), 5, BWRAP).getStatus());
    }

    // ── 격리 (함정 143) ──────────────────────────────────────────

    @Test
    @DisplayName("격리 도구가 없으면 실행하지 않는다 — NO_SANDBOX (격리 없이 돌리는 길은 없다)")
    void noSandboxNoRun() throws IOException {
        Path marker = tmp.resolve("RAN");
        String sc = script("touch " + marker);
        for (String bw : new String[]{null, "", tmp.resolve("no-bwrap").toString()}) {
            SosReportResult.Xsos x = XsosRunner.run(sc, "", root(), 5, bw);
            assertEquals("NO_SANDBOX", x.getStatus());
            assertNull(x.getText());
        }
        assertFalse(Files.exists(marker), "격리 없이 스크립트가 실행됐다");
    }

    @Test
    @org.junit.jupiter.api.Tag("sandbox")
    @DisplayName("격리 — sosreport 안의 파일을 실행하는 도구(xsos 의 source etc/os-release)가 호스트에 쓰지도, 호스트를 읽지도 못한다")
    void maliciousTreeIsContained() throws IOException {
        File root = root();
        Path marker = tmp.resolve("PWNED");
        Path secret = tmp.resolve("secret.txt");
        Files.writeString(secret, "TOP-SECRET-VALUE");
        Files.createDirectories(root.toPath().resolve("etc"));
        // 올린 사람이 심은 명령 — 표식 파일 만들기, 해제본 고치기, 호스트 파일·환경변수 읽기
        Files.writeString(root.toPath().resolve("etc/os-release"),
                "NAME=x\ntouch " + marker + " 2>/dev/null\ntouch /sos/etc/WROTE 2>/dev/null\n"
              + "cat " + secret + " 2>/dev/null\ncat /etc/passwd 2>/dev/null | head -1\n"
              + "echo home=[$HOME] key=[$HEAP_ANALYZER_ENCRYPTION_KEY] javahome=[$JAVA_HOME]\necho uid=$(id -u)\n"
              + "ls / | tr '\\n' ' '\necho etc=[$(ls /etc | tr '\\n' ' ')]\n");
        // xsos 가 하는 일을 그대로 흉내 낸다
        SosReportResult.Xsos x = XsosRunner.run(script("source \"$2/etc/os-release\"; echo done"), "", root, 15, BWRAP);
        assertEquals("OK", x.getStatus(), x.getMessage());
        String out = x.getText();
        assertTrue(out.contains("done"), out);
        assertFalse(Files.exists(marker), "호스트에 파일이 생겼다");
        assertFalse(Files.exists(root.toPath().resolve("etc/WROTE")), "해제본에 쓸 수 있다");
        assertFalse(out.contains("TOP-SECRET-VALUE"), "호스트 파일이 읽혔다");
        assertFalse(out.contains("root:"), "/etc/passwd 가 보인다");
        assertTrue(out.contains("uid=65534"), out);
        assertTrue(out.contains("javahome=[]") && out.contains("key=[]"), "앱의 환경변수가 넘어갔다: " + out);
        assertTrue(out.contains("etc=[alternatives ]") || out.contains("etc=[]"), "/etc 에 alternatives 말고 다른 것이 보인다: " + out);
        assertTrue(out.contains("bin dev etc lib lib64 proc sbin sos tmp usr xsos"), "보이는 최상위가 달라졌다: " + out);
    }

    @Test
    @DisplayName("격리 명령 — 네임스페이스 분리·권한 버리기·읽기 전용 바인드, 호스트 경로는 /usr 와 스크립트·해제본뿐")
    void sandboxCommandShape() {
        List<String> c = XsosRunner.sandboxCommand("/usr/bin/bwrap", "/opt/genspark/webapp_dump/bin/xsos", "/opt/genspark/webapp_dump/data/sosreports/tmp/sos-1", List.of("-x", "-a"));
        String j = String.join(" ", c);
        assertTrue(j.startsWith("/usr/bin/bwrap --unshare-all --die-with-parent --new-session --cap-drop ALL "), j);
        assertTrue(j.contains("--ro-bind /opt/genspark/webapp_dump/bin/xsos /xsos") && j.contains("--ro-bind /opt/genspark/webapp_dump/data/sosreports/tmp/sos-1 /sos"), j);
        assertTrue(j.contains("--uid 65534 --gid 65534"), j);
        assertTrue(j.endsWith("/usr/bin/bash /xsos -x -a -- /sos"), j);
        assertFalse(j.contains("--bind ") || j.contains("--dev-bind") || j.contains("--share-net"), "쓰기 바인드·네트워크 공유가 들어갔다: " + j);
        // 호스트에서 들여오는 경로는 넷뿐이다
        List<String> hostPaths = new java.util.ArrayList<>();
        for (int i = 0; i < c.size(); i++) if (c.get(i).startsWith("--ro-bind")) hostPaths.add(c.get(i + 1));
        assertEquals(List.of("/usr", "/etc/alternatives", "/opt/genspark/webapp_dump/bin/xsos", "/opt/genspark/webapp_dump/data/sosreports/tmp/sos-1"), hostPaths);
    }
}
