package com.heapdump.analyzer.service;

import com.heapdump.analyzer.model.entity.TargetServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 원격 명령 조립의 셸 주입 회귀 테스트 (보안 조사 S1-001, 2026-12-11).
 *
 * <p>세 경로를 막았다.
 * <ol>
 *   <li>서버 {@code host}·{@code sshUser} 가 {@code user@host} 로 따옴표 없이 붙는다 → 허용 문자만 받는다({@code validateSshTarget}).</li>
 *   <li>원격 명령을 큰따옴표로 감싸 {@code $(…)}·백틱이 <b>로컬</b>에서 실행됐다(원격 경로 값, 원격 서버가 돌려준 파일명)
 *       → 작은따옴표로 감싼다.</li>
 *   <li>scp 임시 디렉토리가 {@code > '경로'} 에 이스케이프 없이 들어갔다 → 허용 형식 검사 + 인용 헬퍼.</li>
 * </ol>
 *
 * <p>문자열 비교만으로는 셸이 실제로 어떻게 푸는지 놓친다(RemoteDumpPathGuardTest 의 scp 회귀 이력). 그래서 실제 bash 에
 * ssh 를 인자 덤프 함수로 바꿔 넣고 "ssh 가 받는 원격 명령"과 "부작용 파일이 생겼는지"를 확인한다(SSH 불필요).
 */
class RemoteDumpCommandQuotingTest {

    @TempDir Path tmp;
    private File marker;

    @BeforeEach
    void setUp() {
        assumeTrue(new File("/bin/bash").canExecute(), "bash 없음");
        marker = tmp.resolve("PWNED").toFile();
    }

    private static TargetServer server(String host, String user) {
        TargetServer s = new TargetServer();
        s.setHost(host);
        s.setPort(22);
        s.setSshUser(user);
        s.setDumpPath("/opt/dumps");
        return s;
    }

    private static TargetServer server() { return server("10.0.0.5", "sscuser"); }

    /** 로컬 bash -c 층을 그대로 돌리되 ssh 를 인자 덤프 함수로 바꿔 ssh 가 받는 인자들을 얻는다. */
    private static List<String> sshArgv(String cmd) throws Exception {
        Process p = new ProcessBuilder("bash", "-c", "ssh(){ printf '%s\\0' \"$@\"; }; " + cmd)
                .redirectErrorStream(true).start();
        byte[] out = p.getInputStream().readAllBytes();
        p.waitFor();
        assertEquals(0, p.exitValue(), "로컬 셸 실행 실패: " + cmd);
        List<String> args = new ArrayList<>();
        for (String a : new String(out, StandardCharsets.UTF_8).split("\0", -1)) args.add(a);
        if (!args.isEmpty() && args.get(args.size() - 1).isEmpty()) args.remove(args.size() - 1);
        return args;
    }

    private static String lastArg(List<String> argv) { return argv.get(argv.size() - 1); }

    /** 2026-12-11 이전 조립 방식(큰따옴표 + {@code "} 만 이스케이프) — 동치 비교와 취약 재현용. */
    private static String legacySshCommand(String remoteCommand) {
        return "ssh" + RemoteDumpService.SSH_COMMON_OPTS + " -p 22 sscuser@10.0.0.5"
                + " \"" + remoteCommand.replace("\"", "\\\"") + "\"";
    }

    // ── host·sshUser 검증 ───────────────────────────────────────────

    @Test
    @DisplayName("host·sshUser·port 허용 형식 — 운영 등록값(IPv4·jeus·sscuser·root)과 호스트명·IPv6 는 통과")
    void validTargetsPass() {
        for (String host : new String[]{"192.168.56.8", "192.168.56.4", "192.168.56.11", "was01.example.co.kr", "fe80::1", "db_01"}) {
            for (String user : new String[]{"jeus", "sscuser", "root", "svc_user.1", "_apm", "web-01"}) {
                assertDoesNotThrow(() -> RemoteDumpService.validateSshTarget(server(host, user)), host + " / " + user);
            }
        }
    }

    @Test
    @DisplayName("host·sshUser 에 셸 메타문자·공백·옵션(-)·빈 값이 있으면 거부, port 범위 밖도 거부")
    void maliciousTargetsRejected() {
        String[] badHosts = {"10.0.0.5;touch x", "$(id)", "`id`", "-oProxyCommand=sh", "a b", "host\nx", "h|x", "h&x",
                "h>x", "h'x", "h\"x", "", " ", null, "h".repeat(254)};
        for (String h : badHosts) {
            assertThrows(IllegalArgumentException.class, () -> RemoteDumpService.validateSshTarget(server(h, "sscuser")), "host 허용되면 안 됨: " + h);
        }
        String[] badUsers = {"root;id", "-l", "a b", "$(id)", "`id`", "u'x", "u@x", "u\nx", "", null, "u".repeat(33)};
        for (String u : badUsers) {
            assertThrows(IllegalArgumentException.class, () -> RemoteDumpService.validateSshTarget(server("10.0.0.5", u)), "user 허용되면 안 됨: " + u);
        }
        TargetServer p0 = server();
        p0.setPort(0);
        assertThrows(IllegalArgumentException.class, () -> RemoteDumpService.validateSshTarget(p0));
        TargetServer pBig = server();
        pBig.setPort(70000);
        assertThrows(IllegalArgumentException.class, () -> RemoteDumpService.validateSshTarget(pBig));
    }

    @Test
    @DisplayName("ssh·scp 조립 시점에도 검사한다 — DB 에 이미 들어간 나쁜 값으로 자동 스캔이 돌아도 명령이 만들어지지 않는다")
    void buildersRejectBadTargets() {
        TargetServer bad = server("10.0.0.5;touch /tmp/x", "sscuser");
        assertThrows(IllegalArgumentException.class, () -> RemoteDumpService.buildSshCommandString(bad, "echo OK"));
        assertThrows(IllegalArgumentException.class, () -> RemoteDumpService.scpCommandString(bad, "/opt/dumps/a.hprof", "/tmp/a"));
        TargetServer badUser = server("10.0.0.5", "$(touch /tmp/x)");
        assertThrows(IllegalArgumentException.class, () -> RemoteDumpService.buildSshCommandString(badUser, "echo OK"));
        assertThrows(IllegalArgumentException.class, () -> RemoteDumpService.scpCommandString(badUser, "/opt/dumps/a.hprof", "/tmp/a"));
    }

    // ── 원격 명령 인용 ───────────────────────────────────────────────

    @Test
    @DisplayName("원격 명령 안의 $(…)·백틱·따옴표는 로컬에서 실행되지 않고 ssh 에 글자 그대로 간다")
    void remoteCommandIsNotExpandedLocally() throws Exception {
        String m = marker.getAbsolutePath();
        String[] attacks = {
                "stat -c %s '/opt/dumps/$(touch " + m + ")' 2>/dev/null",
                "file '/var/crash/core.1`touch " + m + "`' 2>&1 || true",
                "echo '; touch " + m + "; '",
                "echo \" $(touch " + m + ") \\\" \\\\ \"",
                "echo a\ntouch " + m,
        };
        for (String remote : attacks) {
            String cmd = RemoteDumpService.buildSshCommandString(server(), remote);
            assertEquals(remote, lastArg(sshArgv(cmd)), "ssh 가 받은 원격 명령이 원문과 다르다: " + cmd);
            assertFalse(marker.exists(), "로컬에서 명령이 실행됐다: " + cmd);
        }
    }

    @Test
    @DisplayName("대조: 종전 큰따옴표 방식은 원격 경로의 $(…) 를 로컬에서 실행했다 — 이 테스트가 그 차이를 잡는다")
    void legacyQuotingWasVulnerable() throws Exception {
        String remote = "stat -c %s '/opt/dumps/$(touch " + marker.getAbsolutePath() + ")' 2>/dev/null";
        sshArgv(legacySshCommand(remote));
        assertTrue(marker.exists(), "종전 방식에서 재현되지 않으면 이 테스트의 셸 시뮬레이션이 잘못된 것");
    }

    @Test
    @DisplayName("실제로 쓰는 원격 명령들은 종전 방식과 새 방식에서 ssh 가 받는 문자열이 같다(동작 변화 없음)")
    void realRemoteCommandsUnchanged() throws Exception {
        String p = "/data/heap dumps/it's";
        String safe = p.replace("'", "'\\''");
        String[] commands = {
                "echo OK && hostname",
                "[ -d '" + safe + "' ] || { echo HEAPDUMP_PATH_NOT_FOUND >&2; exit 2; }; "
                        + "[ -r '" + safe + "' ] || { echo HEAPDUMP_PATH_NOT_READABLE >&2; exit 3; }; "
                        + "find '" + safe + "' -maxdepth 2 -type f \\( -name '*.hprof' -o -name '*.hprof.gz' -o -name '*.bin' \\) "
                        + "! -name '*.log.gz' "
                        + "-printf '%T@|%TY-%Tm-%Td %TH:%TM|%s|%p\\n' || true",
                "find '" + safe + "' -maxdepth 3 -type f \\( -name 'core' -o -name 'core.[0-9]*' -o -name '*.core' \\) "
                        + "-printf '%T@|%TY-%Tm-%Td %TH:%TM|%s|%p\\n' 2>/dev/null || true",
                "file '/var/crash/core.1' '" + safe + "' 2>&1 || true",
                "stat -c %s '" + safe + "' 2>/dev/null || wc -c < '" + safe + "'",
                "echo ZWNobyBoaQo= | base64 -d | sh",
                "tar -czhf - --ignore-failed-read -C / -- 'usr/lib64/libc.so.6' 'opt/app/lib/libx.so'",
        };
        for (String remote : commands) {
            List<String> now = sshArgv(RemoteDumpService.buildSshCommandString(server(), remote));
            List<String> before = sshArgv(legacySshCommand(remote));
            assertEquals(before, now, "원격 명령 전달이 종전과 달라졌다: " + remote);
            assertEquals(remote, lastArg(now));
        }
    }

    @Test
    @DisplayName("ssh 명령 모양: 공통 옵션 뒤 user@host, 원격 명령은 작은따옴표")
    void sshCommandShape() {
        assertEquals("ssh" + RemoteDumpService.SSH_COMMON_OPTS + " -p 22 sscuser@10.0.0.5 'echo OK'",
                RemoteDumpService.buildSshCommandString(server(), "echo OK"));
        assertEquals("ssh" + RemoteDumpService.SSH_COMMON_OPTS + " -p 22 sscuser@10.0.0.5 'ls '\\''a b'\\'''",
                RemoteDumpService.buildSshCommandString(server(), "ls 'a b'"));
    }

    // ── 라이브러리 번들 tar — 인자 주입 (보안 조사 S4-002, 2026-12-14) ─────────────

    @Test
    @DisplayName("번들 tar 명령: -C / 뒤 -- 로 옵션 해석을 끝내고 경로는 앞 / 를 뗀 작은따옴표 인자")
    void libBundleTarCommandShape() {
        assertEquals("tar -czhf - --ignore-failed-read -C / -- 'usr/lib64/libc.so.6' 'opt/app/lib/libx.so'",
                RemoteDumpService.libBundleTarCommand(List.of("/usr/lib64/libc.so.6", "/opt/app/lib/libx.so")));
        // 이름 중간의 '-' 는 정상 라이브러리 이름이다(ld-linux-x86-64, libstdc++-…)
        assertEquals("tar -czhf - --ignore-failed-read -C / -- 'lib64/ld-linux-x86-64.so.2'",
                RemoteDumpService.libBundleTarCommand(List.of("/lib64/ld-linux-x86-64.so.2")));
    }

    @Test
    @DisplayName("번들 tar 명령: '-' 로 시작하는 경로 조각·상대경로·따옴표·제어문자는 거부")
    void libBundleTarCommandRejectsOptionLikePaths() {
        String[] bad = {"/--remove-files", "/-g/tmp/x", "/--to-command=id", "/opt/app/-x.so", "/a//-b.so",
                "usr/lib/libc.so", "/a'b.so", "/a\nb.so", "/a\0b.so"};
        for (String p : bad) {
            assertThrows(IllegalArgumentException.class,
                    () -> RemoteDumpService.libBundleTarCommand(List.of("/lib64/libc.so.6", p)), "허용되면 안 됨: " + p);
        }
        assertThrows(IllegalArgumentException.class, () -> RemoteDumpService.libBundleTarCommand(List.of()));
    }

    @Test
    @DisplayName("실제 GNU tar: 검사를 뚫고 '--remove-files' 가 들어와도 -- 뒤라 파일 이름일 뿐 원본이 남는다(종전 모양은 지운다)")
    void libBundleDoubleDashStopsTarOptionParsing() throws Exception {
        assumeTrue(isGnuTar(), "GNU tar 없음");
        String legit = RemoteDumpService.libBundleTarCommand(List.of("/victim/libv.so"));
        String fixed = legit + " '--remove-files'";                         // 검사 우회를 가정해 직접 덧붙임
        String legacy = legit.replace(" -- ", " ") + " '--remove-files'";   // 2026-12-14 이전 모양

        assertTrue(runTarIn(tmp.resolve("fixed"), fixed), "-- 뒤 '--remove-files' 가 옵션으로 읽혀 원본이 지워졌다");
        assertFalse(runTarIn(tmp.resolve("legacy"), legacy), "대조군: 종전 모양에서 원본이 지워져야 시험이 유효하다");
    }

    private static boolean isGnuTar() {
        try {
            Process p = new ProcessBuilder("tar", "--version").redirectErrorStream(true).start();
            String v = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            p.waitFor();
            return v.contains("GNU tar");
        } catch (Exception e) {
            return false;
        }
    }

    /** {@code -C /} 를 시험 루트로 바꿔 원격 명령을 로컬 tar 로 돌린다. 반환: 원본 라이브러리가 남았는가. */
    private static boolean runTarIn(Path root, String remoteCmd) throws Exception {
        File victim = root.resolve("victim/libv.so").toFile();
        assertTrue(victim.getParentFile().mkdirs());
        java.nio.file.Files.writeString(victim.toPath(), "ELF");
        String cmd = remoteCmd.replace(" -C / ", " -C " + RemoteDumpService.shellSingleQuote(root.toString()) + " ")
                + " > " + RemoteDumpService.shellSingleQuote(root.resolve("out.tgz").toString());
        Process p = new ProcessBuilder("bash", "-c", cmd).redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        p.waitFor();
        assertTrue(root.resolve("out.tgz").toFile().length() > 2, "번들이 만들어지지 않았다: " + cmd);
        return victim.exists();
    }

    // ── scp 임시 디렉토리 ────────────────────────────────────────────

    @Test
    @DisplayName("scp 임시 디렉토리: 절대경로·안전 문자만, 빈 값은 /tmp")
    void scpTempDirValidation() {
        assertEquals("/tmp", RemoteDumpService.normalizeScpTempDir(null));
        assertEquals("/tmp", RemoteDumpService.normalizeScpTempDir("   "));
        assertEquals("/tmp", RemoteDumpService.normalizeScpTempDir("/tmp"));
        assertEquals("/data/scp_tmp", RemoteDumpService.normalizeScpTempDir(" /data/scp_tmp "));
        assertEquals("/opt/heap-dumps/tmp.d+1", RemoteDumpService.normalizeScpTempDir("/opt/heap-dumps/tmp.d+1"));
        String[] bad = {"tmp", "./tmp", "/tmp/a'b", "/tmp/x'; touch /tmp/p; '", "/tmp/a b", "/tmp/a\nmat.cli.path=/x",
                "/tmp/a\rb", "/tmp/../etc", "/tmp/$(id)", "/tmp/`id`", "/tmp/a;b", "/tmp/한글", "/" + "a".repeat(255)};
        for (String d : bad) {
            assertThrows(IllegalArgumentException.class, () -> RemoteDumpService.normalizeScpTempDir(d), "허용되면 안 됨: " + d);
        }
    }

    @Test
    @DisplayName("로컬 경로 인용 헬퍼: 작은따옴표·$(…)·공백·줄바꿈이 든 문자열도 bash 가 한 인자로 그대로 푼다")
    void shellSingleQuoteRoundTrip() throws Exception {
        String m = marker.getAbsolutePath();
        String[] values = {"/tmp/heapdump_libs_ab12cd34.tar.gz", "/tmp/it's here", "/tmp/x'; touch " + m + "; '",
                "/tmp/$(touch " + m + ")", "/tmp/`touch " + m + "`", "/tmp/a\nb", "/tmp/한글 경로"};
        for (String v : values) {
            List<String> argv = sshArgv("ssh " + RemoteDumpService.shellSingleQuote(v));
            assertEquals(List.of(v), argv, "인용이 값을 바꿨다: " + v);
            assertFalse(marker.exists(), "인용된 값이 실행됐다: " + v);
        }
        assertNotNull(RemoteDumpService.shellSingleQuote(""));
    }
}
