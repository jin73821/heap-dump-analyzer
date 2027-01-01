package com.heapdump.analyzer.util;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 예외 → 응답 문구 (보안 조치 S6-006). */
class PublicErrorsTest {

    private static final Logger log = LoggerFactory.getLogger(PublicErrorsTest.class);

    @AfterEach
    void clear() { SecurityContextHolder.clearContext(); }

    private static void login(String role) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken("u", "x",
                List.of(new SimpleGrantedAuthority("ROLE_" + role))));
    }

    @Test
    @DisplayName("경로·SQL 이 든 예외는 고정 문구 + 오류 번호, 우리 문구는 그대로")
    void hidesInternals() {
        String t = PublicErrors.text(log, "저장 실패", new NoSuchFileException("/opt/secret/dir/a.hprof"));
        assertTrue(t.matches("저장 실패 \\(오류 번호 [0-9a-f]{8}\\)"), t);
        assertFalse(PublicErrors.only(log, "실패", new RuntimeException("select * from users")).contains("users"));
        assertEquals("저장 실패: 이름이 겹칩니다", PublicErrors.text(log, "저장 실패", new UserFacingIOException("이름이 겹칩니다")));
        assertEquals("상한을 넘었습니다", PublicErrors.only(log, "실패", new SafeArchive.LimitExceededException("상한을 넘었습니다")));
        assertEquals("파일명이 잘못됐습니다", PublicErrors.only(log, "실패", new IllegalArgumentException("파일명이 잘못됐습니다")));
    }

    @Test
    @DisplayName("JDK·라이브러리가 던진 IllegalArgumentException 은 우리 문구로 보지 않는다")
    void libraryIaeIsInternal() {
        IllegalArgumentException nfe = assertThrows(IllegalArgumentException.class, () -> Integer.parseInt("x1"));
        IllegalArgumentException en = assertThrows(IllegalArgumentException.class, () -> Thread.State.valueOf("NOPE"));
        assertFalse(PublicErrors.isUserFacing(nfe));
        assertFalse(PublicErrors.isUserFacing(en));
        assertFalse(PublicErrors.isUserFacing(new UserFacingException(" ")), "빈 문구");
    }

    @Test
    @DisplayName("디스크 부족은 원인을 알리되 원문(경로)은 싣지 않는다")
    void diskFull() {
        String t = PublicErrors.text(log, "저장 실패", new IOException("/opt/x/a.part: No space left on device"));
        assertTrue(t.startsWith("저장 실패: 서버 디스크 공간이 부족합니다 (오류 번호 "), t);
        assertFalse(t.contains("/opt"));
    }

    @Test
    @DisplayName("외부 연결 오류는 ADMIN 에게만 원인을 준다 — 인증 정보가 없으면 USER 와 같다")
    void viewer() {
        IOException e = new IOException("Connection refused: 10.0.0.5:9200");
        assertFalse(PublicErrors.forViewer(log, "연결 실패", e).contains("10.0.0.5"));
        login("USER");
        assertFalse(PublicErrors.forViewer(log, "연결 실패", e).contains("10.0.0.5"));
        login("ADMIN");
        assertEquals("연결 실패: Connection refused: 10.0.0.5:9200", PublicErrors.forViewer(log, "연결 실패", e));
    }
}
