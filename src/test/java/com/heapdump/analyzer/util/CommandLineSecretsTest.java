package com.heapdump.analyzer.util;

import com.heapdump.analyzer.model.CoreDumpAnalysisResult;
import com.heapdump.analyzer.model.GdbStackFrame;
import com.heapdump.analyzer.service.CoreDumpAnalyzerService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** S8-001(함정 147) — LLM 프롬프트에 싣는 명령줄·인자의 비밀값 가림. 아래 비밀값은 모두 지어낸 것이다. */
class CommandLineSecretsTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "java -Ddb.password=Zx9secret -jar a.jar",
            "java -Djavax.net.ssl.trustStorePassword=Zx9secret a.B",
            "java -Dweblogic.management.password=\"Zx9secret\" a.B",
            "app --db-pass=Zx9secret --port=80",
            "app --token Zx9secret",
            "DB_PASS=Zx9secret ./run.sh",
            "{\"password\":\"Zx9secret\"}",
            "mysql -uroot -pZx9secret HEAPDB",
            "/usr/bin/mysqldump --password=Zx9secret db",
            "sshpass -p Zx9secret ssh u@h",
            "sqlcmd -U sa -P Zx9secret",
            "redis-cli -a Zx9secret ping",
            "ldapsearch -D cn=a -w Zx9secret",
            "sqlplus scott/Zx9secret@ORCL",
            "java -Durl=jdbc:oracle:thin:scott/Zx9secret@db:1521:X a.B",
            "curl -u user:Zx9secret https://h/",
            "curl -H Authorization: Bearer Zx9secretabc https://h/",
            "curl -H Authorization: Basic Zx9secret== https://h/",
            "app postgres://u:Zx9secret@h/db",
            "app postgres://u:Zx9p@Zx9secret@h/db",
            "app postgres://u:Zx9secr…",
            "openssl rsa -passin pass:Zx9secret -in k.pem",
            "keytool -list -storepass Zx9secret -keystore k.jks",
            "app sk-Zx9secretZx9secret01",
            "password=0x7ffe1234 \"Zx9 secret\", len=8",
            "argv0=0x7ffe12 \"--password=Zx9secret",
    })
    @DisplayName("비밀값이 남지 않는다")
    void hidesSecret(String line) {
        String m = CommandLineSecrets.mask(line);
        assertFalse(m.contains("Zx9") || m.contains("secr\"") || m.contains("secret\""), line + " => " + m);
        assertTrue(m.contains(CommandLineSecrets.MASK), m);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/usr/bin/java -Xmx2g -XX:+UseG1GC -Dserver.port=8080 -jar app.jar",
            "/usr/sbin/mysqld --port=3306 --pid-file=/run/m.pid",
            "ssh -p 22 u@h",
            "mkdir -p /a/b",
            "/usr/lib/systemd/systemd-ask-password-agent",
            "Dec  1 09:00:01 h sshd[1]: Failed password for root from 192.0.2.7 port 22 ssh2",
            "kernel: Out of memory: Killed process 4242 (java)",
            "Pass 1: Checking inodes",
            "app http://h:8080",
            "app http://h:8080/a?b=c",
            "/srv/a/b@c /x",
            "app --password --verbose",
    })
    @DisplayName("진단에 필요한 옵션·로그는 그대로 둔다")
    void keepsOrdinaryLines(String line) {
        assertEquals(line, CommandLineSecrets.mask(line));
    }

    @Test
    @DisplayName("null·빈 문자열, 반복 문자로 만든 긴 줄도 금방 끝난다")
    void edgeCases() {
        assertNull(CommandLineSecrets.mask(null));
        assertEquals("", CommandLineSecrets.mask(""));
        for (String u : List.of("a", "-", "password", "-password-", "a.a-", "password \t", "a:", "a/", "\"", "0x1 \"\\", "mysql -p")) {
            String s = u.repeat(200_000 / u.length());
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> CommandLineSecrets.mask(s), u);
        }
    }

    @Test
    @DisplayName("코어 덤프 프롬프트 — 실행 명령과 Frame #0 인자의 비밀번호가 나가지 않는다")
    void corePrompt() {
        CoreDumpAnalysisResult r = new CoreDumpAnalysisResult();
        r.setCoreProgramName("/opt/app/bin/server --password=Zx9secretA --port=80");
        GdbStackFrame f = new GdbStackFrame();
        f.setFunction("login");
        f.setArgs("user=0x1 \"kim\", password=0x7ffe \"Zx9secretB\"");
        r.setMainBacktrace(new java.util.ArrayList<>(List.of(f)));
        String p = Mockito.mock(CoreDumpAnalyzerService.class, Mockito.CALLS_REAL_METHODS).buildCrashPrompt(r);
        assertFalse(p.contains("Zx9secret"), p);
        assertTrue(p.contains("--password=**** --port=80") && p.contains("\"kim\""), p);
    }
}
