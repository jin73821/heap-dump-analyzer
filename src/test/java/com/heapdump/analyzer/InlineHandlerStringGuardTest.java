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
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 보안 조사 S3-006 — 인라인 이벤트 속성({@code onclick="…"})의 JS 문자열 안에 HTML 이스케이프한 값을 넣지 않는다.
 *
 * <p>{@code onclick="f('" + escHtml(x) + "')"} 에서 {@code escHtml} 은 {@code '} 를 {@code &#39;} 로 바꾸지만,
 * 브라우저가 속성값을 읽을 때 {@code &#39;} 를 다시 {@code '} 로 되돌려 JS 문자열을 벗어난다. 뒤에 붙인
 * {@code .replace(/'/g, "\\'")} 는 이미 {@code '} 가 없어진 뒤라 아무 일도 하지 않는다. 힙 덤프 클래스명·누수 규칙 이름·
 * 업로드 파일명이 이 길로 들어갔다(6곳). 값은 {@code data-*}(escHtml)에 두고 {@code this.dataset} 으로 읽는다
 * (FRONTEND.md 함정 112).
 */
class InlineHandlerStringGuardTest {

    private static final Path JS_ROOT  = Paths.get("src/main/resources/static/js");
    private static final Path TPL_ROOT = Paths.get("src/main/resources/templates");

    /**
     * {@code on이벤트="} 속성 안에서(다음 {@code "} 전까지) JS 문자열을 여는 {@code \'} 바로 뒤에 이스케이프 함수 호출 값을
     * 이어 붙이는 모양. 템플릿·JS 소스 텍스트 기준이다.
     */
    static final Pattern JS_STRING_IN_HANDLER = Pattern.compile(
            "on[a-z]+=\\\\?\"[^\"]*?\\\\''\\s*\\+\\s*(?:Common\\.)?\\w*[eE]sc\\w*\\(");

    @Test
    @DisplayName("static/js · templates 의 인라인 이벤트 속성에 escHtml 값을 JS 문자열로 넣는 곳이 없다")
    void noEscapedValueInsideInlineHandlerString() throws IOException {
        List<String> hits = new ArrayList<>();
        for (Path root : List.of(JS_ROOT, TPL_ROOT)) {
            try (Stream<Path> s = Files.walk(root)) {
                for (Path p : s.filter(Files::isRegularFile)
                        .filter(p -> p.toString().endsWith(".js") || p.toString().endsWith(".html"))
                        .filter(p -> !p.toString().contains("/lib/"))
                        .collect(Collectors.toList())) {
                    String src = Files.readString(p, StandardCharsets.UTF_8);
                    Matcher m = JS_STRING_IN_HANDLER.matcher(src);
                    while (m.find()) {
                        int line = 1 + (int) src.substring(0, m.start()).chars().filter(c -> c == '\n').count();
                        hits.add(p + ":" + line);
                    }
                }
            }
        }
        assertEquals(List.of(), hits, "data-* + this.dataset 으로 바꿀 것 (FRONTEND.md 함정 112)");
    }

    @Test
    @DisplayName("검사 정규식 자체 — 고치기 전 6곳의 모양은 잡고, 안전한 모양은 통과시킨다")
    void patternDetectsKnownShapes() {
        // 고치기 전 모양 (leak-rules.html · gc-log-index.js · analyze.js)
        assertTrue(JS_STRING_IN_HANDLER.matcher(
                "'<button class=\"row-btn del\" onclick=\"openDelete(\\'library\\',' + r.id + ',\\'' + escHtml(r.libraryName) + '\\')\">삭제</button>'").find());
        assertTrue(JS_STRING_IN_HANDLER.matcher(
                "'<button onclick=\"removeGcFile(\\'' + esc(f.name).replace(/'/g, \"\\\\'\") + '\\')\">'").find());
        assertTrue(JS_STRING_IN_HANDLER.matcher(
                "h += 'onclick=\"showPanel(\\'suspects\\');x(function(){\\n"
                        + "h += 'if(t===\\'' + escHtml(s.title).replace(/'/g, \"\\\\'\") + '\\'){';").find(), "여러 줄에 걸친 onclick");
        // 지금 쓰는 안전한 모양
        assertFalse(JS_STRING_IN_HANDLER.matcher(
                "'<button data-name=\"' + escHtml(r.name) + '\" onclick=\"openDelete(\\'fallback\\',' + r.id + ',this.dataset.name)\">'").find());
        // HTML 본문 문맥의 작은따옴표는 대상이 아니다(속성 밖)
        assertFalse(JS_STRING_IN_HANDLER.matcher(
                "'<strong>\\'' + escapeHtml(existingName) + '\\'</strong>'").find());
    }
}
