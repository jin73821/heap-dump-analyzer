package com.heapdump.analyzer;

import com.heapdump.analyzer.service.UserService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 개인 메모장 글꼴의 출처 정합 (2026-12-18 제보: 메모장 글꼴이 흔들린다 — FRONTEND.md 함정 111).
 *
 * <p>메모 칸은 서버가 렌더한 {@code data-memo-font} 속성과 common.css 의 {@code [data-memo-font]} 규칙으로
 * 글꼴을 정한다. 키 목록이 세 곳(UserService·memo.js·common.css)에 있으므로 하나라도 어긋나면
 * 그 키를 고른 사용자의 메모가 브라우저 기본 글꼴로 그려진다. 또 나눔고딕코딩만 {@code font-display: block}
 * 인데, 이 글꼴을 다른 화면이 쓰기 시작하면 그 화면의 글자가 받는 동안 숨겨진다.
 */
class MemoFontSourceTest {

    private static final Path STATIC = Paths.get("src/main/resources/static");
    private static final Path TPL = Paths.get("src/main/resources/templates");

    private static String read(Path p) throws IOException {
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }

    private static List<String> fontFaces(String css) {
        List<String> out = new ArrayList<>();
        Matcher m = Pattern.compile("@font-face\\s*\\{[^}]*}").matcher(css);
        while (m.find()) out.add(m.group());
        return out;
    }

    @Test
    @DisplayName("메모 글꼴 키는 UserService · memo.js · common.css 세 곳이 같다")
    void fontKeysAgree() throws IOException {
        Set<String> server = new TreeSet<>(UserService.ALLOWED_MEMO_FONTS);

        String js = read(STATIC.resolve("js/memo.js"));
        Matcher km = Pattern.compile("Memo\\.FONT_KEYS\\s*=\\s*\\[([^\\]]*)]").matcher(js);
        assertTrue(km.find(), "memo.js 에 Memo.FONT_KEYS 가 없다");
        Set<String> client = new TreeSet<>();
        Matcher q = Pattern.compile("'([^']+)'").matcher(km.group(1));
        while (q.find()) client.add(q.group(1));
        assertEquals(server, client, "memo.js 키 목록이 서버 허용 목록과 다르다");

        String css = read(STATIC.resolve("css/common.css"));
        Set<String> rules = new TreeSet<>();
        Matcher r = Pattern.compile("\\[data-memo-font=\"([^\"]+)\"]\\s*\\{\\s*font-family:").matcher(css);
        while (r.find()) rules.add(r.group(1));
        assertEquals(server, rules, "common.css 의 [data-memo-font] 규칙이 키 목록과 다르다 — 빠진 키는 기본 글꼴로 그려진다");
    }

    @Test
    @DisplayName("나눔고딕코딩 @font-face 만 block 이고 D2Coding·JetBrains Mono 는 swap 이다")
    void onlyNanumBlocks() throws IOException {
        List<String> faces = fontFaces(read(STATIC.resolve("css/common.css")));
        int nanum = 0;
        for (String f : faces) {
            if (f.contains("'Nanum Gothic Coding'")) {
                nanum++;
                assertTrue(f.contains("font-display: block"),
                        "나눔고딕코딩 조각이 block 이 아니다 — 받는 동안 대체 글꼴로 그렸다가 바꿔 그려 메모가 흔들린다:\n" + f);
            } else {
                // 이 둘은 --font-mono 로 모든 화면이 쓴다 — block 이면 화면 곳곳의 숫자·한글이 받는 동안 숨겨진다
                assertTrue(f.contains("font-display: swap"), "메모 전용이 아닌 글꼴이 swap 이 아니다:\n" + f);
            }
        }
        assertTrue(nanum > 50, "나눔고딕코딩 조각을 찾지 못했다: " + nanum);
    }

    @Test
    @DisplayName("나눔고딕코딩(block)은 메모장 밖에서 쓰지 않는다")
    void nanumStaysInMemo() throws IOException {
        List<Path> files;
        try (Stream<Path> s = Stream.concat(Files.walk(STATIC), Files.walk(TPL))) {
            files = s.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".css") || p.toString().endsWith(".js") || p.toString().endsWith(".html"))
                    .collect(Collectors.toList());
        }
        List<String> leaks = new ArrayList<>();
        for (Path p : files) {
            String name = p.getFileName().toString();
            String text = read(p);
            if (!text.contains("Nanum Gothic Coding")) continue;
            if (name.equals("memo.js")) continue;   // 조각 미리 받기에서 family 이름을 비교한다
            if (name.equals("common.css")) {
                // @font-face 와 [data-memo-font] 규칙 밖의 font-family 선언에 나오면 다른 화면이 쓰게 된다
                for (String line : text.split("\n")) {
                    String t = line.trim();
                    if (!t.contains("font-family") || !t.contains("Nanum Gothic Coding")) continue;
                    if (t.equals("font-family: 'Nanum Gothic Coding';") || t.startsWith("[data-memo-font=")) continue;
                    leaks.add("common.css: " + t);
                }
                continue;
            }
            leaks.add(p.toString());
        }
        assertTrue(leaks.isEmpty(), "메모장 밖에서 나눔고딕코딩을 쓴다 — font-display: block 이라 받는 동안 글자가 숨겨진다: " + leaks);
    }

    @Test
    @DisplayName("메모 글꼴 preload 파일은 실제로 있고 common.css @font-face 와 같은 경로다")
    void preloadMatchesFontFace() throws IOException {
        String frag = read(TPL.resolve("fragments/memo-font.html"));
        String css = read(STATIC.resolve("css/common.css"));
        Matcher m = Pattern.compile("rel=\"preload\" href=\"(/fonts/[^\"]+)\" as=\"font\" type=\"font/woff2\" crossorigin").matcher(frag);
        int n = 0;
        while (m.find()) {
            n++;
            String href = m.group(1);
            assertTrue(Files.isRegularFile(STATIC.resolve(href.substring(1))), href + " 파일이 없다");
            assertTrue(css.contains("url('" + href + "')") || css.contains("url(" + href + ")"),
                    href + " 가 common.css @font-face 에 없다 — 받아 놓고 쓰지 않는다(이름을 바꿀 때 함께 바꿀 것, 함정 96)");
        }
        assertEquals(2, n, "preload 줄을 찾지 못했다(형식이 바뀌면 crossorigin 이 빠졌는지 확인 — 빠지면 같은 파일을 두 번 받는다)");
        assertFalse(frag.contains("nanum-"), "나눔 조각은 preload 하지 않는다(어느 조각이 필요한지 미리 모른다)");
    }
}
