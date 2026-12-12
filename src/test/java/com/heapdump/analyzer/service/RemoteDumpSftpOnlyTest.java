package com.heapdump.analyzer.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SFTP 전용 계정에서 연결 테스트·스캔 사유가 비던 문제 (2026-12-10, 함정 98).
 *
 * <p>sshd 는 {@code ForceCommand internal-sftp} 계정에 명령 실행이 들어오면 {@code This service allows sftp connections only.}
 * 를 <b>stdout</b> 으로 내고 exit 1 로 끝낸다(stderr 는 비어 있음 — 로컬 sshd 로 실측). 종전 코드는 사유를 stderr 에서만 찾아
 * 연결 테스트 화면·서버 상태엔 "SSH 연결 실패: " 만 남았고 테스트는 로그도 없었다. 스캔은 "원격 명령 실행 실패 (exit 1)" 였다.
 *
 * <p>고정하는 것: ① stdout 의 거절 문구 → SFTP 전용 안내 + {@code SFTP_ONLY} ② stderr 가 비면 stdout 을 사유로(nologin 등)
 * ③ stderr 가 있으면 stderr 가 우선 ④ 둘 다 비면 exit 코드 문구.
 */
class RemoteDumpSftpOnlyTest {

    /** 로컬 sshd(ForceCommand internal-sftp)에 {@code ssh … "echo OK && hostname"} 을 보냈을 때 받은 stdout 그대로. */
    private static final String SFTP_ONLY_STDOUT = "This service allows sftp connections only.\n";

    @Test
    @DisplayName("stdout 의 SFTP 거절 문구 → 원인 안내 + SFTP_ONLY (stderr 는 비어 있다)")
    void sftpOnlyRefusalOnStdout() {
        String reason = RemoteDumpService.sshFailureReason(1, SFTP_ONLY_STDOUT, "");
        assertEquals(RemoteDumpService.SFTP_ONLY_MESSAGE, reason);
        assertTrue(reason.contains("This service allows sftp connections only."), "원문이 남아야 로그를 grep 할 수 있다: " + reason);
        assertEquals("SFTP_ONLY", RemoteDumpService.sshFailureCode(SFTP_ONLY_STDOUT, ""));
        assertTrue(RemoteDumpService.isSftpOnly(null, "this service ALLOWS SFTP CONNECTIONS ONLY."), "대소문자·stderr 무관");
    }

    @Test
    @DisplayName("stderr 가 비면 stdout 이 사유 — nologin 셸 문구")
    void stdoutIsFallbackReason() {
        String nologin = "This account is currently not available.\n";
        assertEquals("This account is currently not available.", RemoteDumpService.sshFailureReason(1, nologin, ""));
        assertEquals("SSH_ERROR", RemoteDumpService.sshFailureCode(nologin, ""));
    }

    @Test
    @DisplayName("stderr 가 있으면 stderr 우선 — 접속 실패 원인은 ssh 가 stderr 로 낸다")
    void stderrWins() {
        String stderr = "ssh: connect to host 10.0.0.5 port 22: Connection refused\n";
        assertEquals("ssh: connect to host 10.0.0.5 port 22: Connection refused",
                RemoteDumpService.sshFailureReason(255, "partial\n", stderr));
        assertEquals("SSH_ERROR", RemoteDumpService.sshFailureCode("partial\n", stderr));
    }

    @Test
    @DisplayName("둘 다 비면 exit 코드 문구, 긴 stdout 은 꼬리 300자")
    void emptyAndLong() {
        assertEquals("원격 명령 실행 실패 (exit 1)", RemoteDumpService.sshFailureReason(1, "", null));
        assertEquals("원격 명령 실행 실패 (exit 1)", RemoteDumpService.sshFailureReason(1, null, "  \n"));
        String longOut = "x".repeat(500) + "\nfinal cause\n";
        String r = RemoteDumpService.sshFailureReason(1, longOut, "");
        assertTrue(r.startsWith("…") && r.endsWith("final cause"), r);
        assertFalse(r.length() > RemoteDumpService.ERROR_MSG_MAX + 1, "상한 + 말줄임표 1자: " + r.length());
    }
}
