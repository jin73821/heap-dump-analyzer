package com.heapdump.analyzer.controller;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 보안 조치 S1-009 후속 (2026-12-13) — DB 설정 저장·연결 시험은 host·port·database 를 JDBC URL 에 그대로 잇는다.
 * 형식 검사로 드라이버 옵션 끼워 넣기(예: allowLoadLocalInfile)와 설정 파일 줄 주입을 막는다.
 */
class DatabaseSettingsValidationTest {

    private static String v(String host, String port, String db, String user) {
        return HeapSystemApiController.validateDbTarget(host, port, db, user);
    }

    @Test
    @DisplayName("정상 값 — 호스트 이름·IPv4·IPv6·기본 DB")
    void acceptsNormalTargets() {
        assertNull(v("192.168.56.9", "3306", "HEAPDB", "heap_user"));
        assertNull(v("db-01.internal.example", "13306", "heap_db$2", "u"));
        assertNull(v("[fe80::1]", "3306", "HEAPDB", "heap_user"));
    }

    @Test
    @DisplayName("URL 옵션·경로·줄바꿈을 끼워 넣는 호스트·DB 이름은 거부")
    void rejectsInjection() {
        assertNotNull(v("evil:3306/x?allowLoadLocalInfile=true#", "3306", "HEAPDB", "u"));
        assertNotNull(v("evil.example/", "3306", "HEAPDB", "u"));
        assertNotNull(v("db\nspring.datasource.url=jdbc:x", "3306", "HEAPDB", "u"));
        assertNotNull(v("db", "3306", "HEAPDB?allowLocalInfile=true", "u"));
        assertNotNull(v("db", "3306", "HEAP/DB", "u"));
        assertNotNull(v("db", "3306", "", "u"));
    }

    @Test
    @DisplayName("포트는 1~65535 숫자만")
    void rejectsBadPort() {
        assertNotNull(v("db", "0", "HEAPDB", "u"));
        assertNotNull(v("db", "65536", "HEAPDB", "u"));
        assertNotNull(v("db", "3306/x", "HEAPDB", "u"));
        assertNotNull(v("db", "", "HEAPDB", "u"));
    }

    @Test
    @DisplayName("계정 이름은 제어 문자·80자 초과를 거부")
    void rejectsBadUsername() {
        assertNotNull(v("db", "3306", "HEAPDB", "u\nother=1"));
        assertNotNull(v("db", "3306", "HEAPDB", "u".repeat(81)));
    }
}
