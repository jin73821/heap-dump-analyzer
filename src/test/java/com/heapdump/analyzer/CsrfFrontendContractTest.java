package com.heapdump.analyzer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CSRF 전면 보호(보안 조치 S1-003·S1-004·S1-008, 2026-12-12)의 화면 쪽 계약 — FRONTEND.md 함정 102.
 *
 * <p>서버가 /api/** 의 CSRF 면제를 없앴으므로 화면이 토큰을 빠뜨리면 그 작업이 401(세션 만료 안내)로 실패한다.
 * 호출부 80여 곳 대신 common.js 한 곳이 붙이므로, 그 한 곳과 토큰의 출처(meta)가 깨지지 않게 지킨다.
 */
class CsrfFrontendContractTest {

    private static final Path RES = Paths.get("src/main/resources");

    private static String read(String rel) throws IOException {
        return new String(Files.readAllBytes(RES.resolve(rel)), StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("common.js — 같은 출처 fetch·XHR 에 토큰 헤더를 붙이고, 이미 있으면 두지 않으며, 다른 출처엔 안 붙인다")
    void commonJsWrapsFetchAndXhr() throws IOException {
        String js = read("static/js/common.js");
        assertTrue(js.contains("global.fetch = csrfFetch"), "fetch 감싸기");
        assertTrue(js.contains("xp.send = function"), "XHR send 감싸기");
        assertTrue(js.contains("if (!h.has(name))"), "이미 헤더가 있으면 그대로(이중 값이면 토큰 불일치)");
        assertTrue(js.contains("this.__csrfHeaderSet"), "XHR 도 직접 붙인 헤더를 기억해야 한다");
        assertTrue(js.contains("sameOrigin(url)") && js.contains("sameOrigin(this.__csrfUrl)"), "다른 출처로 토큰 유출 금지");
        assertTrue(js.contains("Common.withCsrfParam = function"), "EventSource 용 쿼리 토큰");
    }

    @Test
    @DisplayName("EventSource 는 모두 Common.withCsrfParam 을 거친다(헤더를 못 붙이는 SSE — 서버가 토큰을 요구)")
    void eventSourcesCarryToken() throws IOException {
        List<String> bad = new ArrayList<>();
        Pattern p = Pattern.compile("new EventSource\\(([^)]*)\\)");
        for (Path f : files()) {
            String s = new String(Files.readAllBytes(f), StandardCharsets.UTF_8);
            Matcher m = p.matcher(s);
            while (m.find()) {
                if (!m.group(1).startsWith("Common.withCsrfParam(")) bad.add(RES.relativize(f) + ": " + m.group());
            }
        }
        assertTrue(bad.isEmpty(), "토큰 없는 EventSource: " + bad);
    }

    @Test
    @DisplayName("배너(=common.js)를 싣는 화면은 모두 <head> 에 _csrf meta 가 있다")
    void bannerPagesHaveCsrfMeta() throws IOException {
        List<String> missing = new ArrayList<>();
        for (Path f : files()) {
            if (!f.toString().endsWith(".html") || f.toString().contains("fragments")) continue;
            String s = new String(Files.readAllBytes(f), StandardCharsets.UTF_8);
            if (!s.contains("fragments/banner")) continue;
            int head = s.indexOf("</head>");
            if (head < 0 || !s.substring(0, head).contains("name=\"_csrf\"")) missing.add(RES.relativize(f).toString());
        }
        assertTrue(missing.isEmpty(), "_csrf meta 없는 화면(이 화면의 POST 는 모두 401): " + missing);
    }

    @Test
    @DisplayName("common.js 를 싣지 않는 로그인 화면은 계정 신청 요청에 토큰을 직접 붙인다")
    void loginSignupSendsToken() throws IOException {
        String s = read("templates/login.html");
        int at = s.indexOf("fetch('/api/account-requests'");
        assertTrue(at > 0);
        String before = s.substring(Math.max(0, at - 600), at);
        assertTrue(before.contains("meta[name=\"_csrf\"]") && before.contains("signupHeaders[csrfHeaderMeta.content]"),
                "계정 신청 요청의 CSRF 헤더");
        assertFalse(s.contains("src=\"/js/common.js"), "이 테스트의 전제(로그인 화면은 common.js 없음)가 바뀌면 다시 볼 것");
    }

    private static List<Path> files() throws IOException {
        List<Path> out = new ArrayList<>();
        for (String dir : new String[]{"templates", "static/js"}) {
            try (Stream<Path> w = Files.walk(RES.resolve(dir))) {
                w.filter(Files::isRegularFile)
                        .filter(f -> f.toString().endsWith(".html") || f.toString().endsWith(".js"))
                        .forEach(out::add);
            }
        }
        return out;
    }
}
