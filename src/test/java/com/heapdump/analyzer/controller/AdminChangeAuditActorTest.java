package com.heapdump.analyzer.controller;

import com.heapdump.analyzer.util.AuthUtil;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.Principal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 관리·변경 작업 감사 로그의 수행자(by=) 가드 (보안 조사 S1-005, 2026-12-12).
 *
 * <p>규칙: 관리·변경 작업은 {@code [Domain] action=… by={who}} 를 남긴다({@code CLAUDE.md}). 조사 때 상태를 바꾸는
 * 핸들러 51행이 by= 없이 남거나 아예 남기지 않았다 — 설정 변경은 {@code [Settings] Session timeout changed to {}h}
 * 처럼 수행자가 없었고, 사용자 생성({@code POST /api/admin/users})은 로그 자체가 없었다.
 *
 * <p>{@link FileOpAuditActorTest} 를 넓힌 것이다. 아래 컨트롤러의 POST/PUT/DELETE 핸들러마다
 * <ol>
 *   <li>{@link Principal}(또는 그 하위형 {@code Authentication})을 파라미터로 받는다 — 없으면 by= 를 쓸 방법이 없다(리플렉션).</li>
 *   <li>메서드 본문의 문자열 리터럴에 {@code by=} 가 있다 — 소스를 읽어 시그니처부터 중괄호 균형으로 본문을 잘라 본다.
 *       주석 안의 by= 는 세지 않는다.</li>
 * </ol>
 * 새 엔드포인트를 추가하며 감사 로그를 빠뜨리면 여기서 걸린다. 수행자를 넘겨받은 서비스가 대신 남기는 경우는
 * {@link #BY_LOGGED_ELSEWHERE} 에 어디서 남기는지 적고, 그 로그 줄에 by= 가 있는지도 함께 확인한다.
 */
class AdminChangeAuditActorTest {

    private static final Path MAIN_JAVA = Paths.get("src/main/java");

    /** 관리·설정·계정 변경을 다루는 컨트롤러. 파일 조작 컨트롤러는 {@link FileOpAuditActorTest} 가 본다. */
    private static final List<Class<?>> CONTROLLERS = List.of(
            AccountController.class, AccountRequestController.class, AdminController.class,
            AiChatController.class, HeapAiApiController.class, HeapSystemApiController.class,
            ServerController.class);

    /**
     * 두 검사 모두에서 뺄 핸들러("Class#method") — 추가할 때는 이유를 주석으로 남길 것.
     * 미리보기처럼 아무것도 바꾸지 않는 POST(본문 전달용)가 여기에 온다. 지금 위 컨트롤러에는 해당이 없다.
     */
    private static final Set<String> EXEMPT = Set.of();

    /** 수행자 파라미터 검사만 뺄 핸들러 — 인증 없이 들어오는 경로. 본문 by= 검사는 그대로 한다. */
    private static final Set<String> ANONYMOUS = Set.of(
            "AccountRequestController#submit");   // 비인증 가입 신청(permitAll) — Principal 이 늘 null 이라 by=anonymous 를 직접 쓴다

    /**
     * 본문 by= 검사만 뺄 핸들러 → {서비스 소스 경로(src/main/java 기준), 그 로그 줄을 찾을 문자열}.
     * 수행자를 넘겨받은 서비스·헬퍼가 같은 요청 안에서 by= 를 남긴다 — 컨트롤러에서 한 번 더 남기면 줄이 겹친다.
     * 가리킨 로그 줄에 by= 가 없으면 실패한다.
     */
    private static final Map<String, String[]> BY_LOGGED_ELSEWHERE = Map.of(
            "AccountController#memoHistoryDelete",
            new String[]{"com/heapdump/analyzer/service/MemoHistoryService.java", "[MemoHistory] action=delete "},
            "AccountController#memoHistoryClear",
            new String[]{"com/heapdump/analyzer/service/MemoHistoryService.java", "[MemoHistory] action=clear-history "},
            "AccountRequestController#approve",
            new String[]{"com/heapdump/analyzer/service/AccountRequestService.java", "[AccountRequest] approved "},
            "AccountRequestController#reject",
            new String[]{"com/heapdump/analyzer/service/AccountRequestService.java", "[AccountRequest] rejected "},
            "AdminController#terminateSession",   // 단건·일괄 공용 — 2026-12-13 부터 UserSessionService.terminate 가 남긴다(S2-002)
            new String[]{"com/heapdump/analyzer/service/UserSessionService.java", "[Session] action=terminate target="});

    @Test
    @DisplayName("관리·변경 핸들러는 모두 Principal/Authentication 을 받는다")
    void handlersReceiveActor() {
        List<String> missing = new ArrayList<>();
        int checked = 0;
        for (Class<?> c : CONTROLLERS) {
            for (Method m : c.getDeclaredMethods()) {
                if (!isChangeHandler(m)) continue;
                String key = key(c, m);
                if (EXEMPT.contains(key) || ANONYMOUS.contains(key)) continue;
                checked++;
                boolean hasActor = Arrays.stream(m.getParameterTypes()).anyMatch(Principal.class::isAssignableFrom);
                if (!hasActor) missing.add(key);
            }
        }
        assertTrue(checked >= 60, "검사 대상이 너무 적다 — 매핑 탐지가 깨졌을 수 있다: " + checked);
        assertTrue(missing.isEmpty(), "수행자(by=)를 기록할 수 없는 변경 핸들러: " + missing);
    }

    @Test
    @DisplayName("관리·변경 핸들러 본문에는 by= 감사 로그가 있다")
    void handlersLogActor() throws IOException {
        List<String> missing = new ArrayList<>();
        int checked = 0;
        for (Class<?> c : CONTROLLERS) {
            String src = read(MAIN_JAVA.resolve(c.getName().replace('.', '/') + ".java"));
            for (Method m : c.getDeclaredMethods()) {
                if (!isChangeHandler(m)) continue;
                String key = key(c, m);
                if (EXEMPT.contains(key) || BY_LOGGED_ELSEWHERE.containsKey(key)) continue;
                checked++;
                if (!methodBody(src, m.getName()).contains("by=")) missing.add(key);
            }
        }
        assertTrue(checked >= 60, "검사 대상이 너무 적다 — 매핑 탐지가 깨졌을 수 있다: " + checked);
        assertTrue(missing.isEmpty(),
                "by= 감사 로그가 없는 변경 핸들러 — [Domain] action=… by={who} 를 남기거나, 서비스가 남기면 BY_LOGGED_ELSEWHERE 에 적을 것: "
                        + missing);
    }

    @Test
    @DisplayName("서비스가 대신 남기는 핸들러 — 가리킨 로그 줄에 by= 가 있고, 핸들러는 실제 변경 핸들러다")
    void delegatedLogsCarryActor() throws IOException {
        for (Map.Entry<String, String[]> e : BY_LOGGED_ELSEWHERE.entrySet()) {
            String src = stripComments(read(MAIN_JAVA.resolve(e.getValue()[0])));
            String needle = e.getValue()[1];
            int at = src.indexOf(needle);
            assertTrue(at >= 0, e.getKey() + " — " + e.getValue()[0] + " 에서 로그 줄을 찾지 못했다: " + needle);
            int end = src.indexOf(';', at);
            assertTrue(src.substring(at, end).contains("by="),
                    e.getKey() + " — 대신 남긴다는 로그 줄에 by= 가 없다: " + src.substring(at, end));
        }
        // 오타·삭제로 예외 목록이 아무것도 가리키지 않게 되는 것을 막는다
        List<String> stale = new ArrayList<>();
        for (String k : BY_LOGGED_ELSEWHERE.keySet()) if (!isKnownHandler(k)) stale.add(k);
        for (String k : ANONYMOUS) if (!isKnownHandler(k)) stale.add(k);
        for (String k : EXEMPT) if (!isKnownHandler(k)) stale.add(k);
        assertTrue(stale.isEmpty(), "예외 목록에 없는(또는 POST/PUT/DELETE 가 아닌) 핸들러가 있다: " + stale);
    }

    @Test
    @DisplayName("본문 추출 — 문자열·주석 속 중괄호에 흔들리지 않고, 주석 속 by= 는 세지 않는다")
    void bodyExtractorHandlesTrickyShapes() {
        String src = String.join("\n",
                "class X {",
                "    // public void a() { 주석 속 선언은 무시 }",
                "    @PostMapping(\"/a\")",
                "    public ResponseEntity<Map<String, Object>> a(@RequestBody Map<String, String> b, Principal p) {",
                "        String s = \"{ 문자열 속 중괄호 }\";",
                "        char c = '{';",
                "        /* } 블록 주석 속 닫는 중괄호 */",
                "        if (s != null) { logger.info(\"[X] action=a by={}\", who(p)); }",
                "        return null;",
                "    }",
                "    public void b() {",
                "        // by= 를 주석에만 적었다",
                "        logger.info(\"[X] action=b\");",
                "    }",
                "    public void c() { logger.info(\"[X] '{' action=c\"); }",
                "}");
        String a = methodBody(src, "a");
        assertTrue(a.contains("by="), "문자열 리터럴 속 by= 를 못 찾았다");
        assertTrue(a.trim().endsWith("}") && a.contains("return null;"), "본문을 끝까지 자르지 못했다: " + a);
        assertFalse(a.contains("public void b"), "다음 메서드까지 넘어갔다 — 문자열·문자·주석 속 중괄호를 셌다");
        assertFalse(methodBody(src, "b").contains("by="), "주석 속 by= 를 세고 있다");
        assertTrue(methodBody(src, "c").contains("action=c"), "문자열 속 작은따옴표에 흔들렸다");
    }

    @Test
    @DisplayName("AuthUtil.logSafe — 줄바꿈·제어문자를 지워 로그 한 줄을 지키고 길이를 자른다")
    void logSafeKeepsOneLine() {
        assertEquals("null", AuthUtil.logSafe(null));
        assertEquals("alice", AuthUtil.logSafe("alice"));
        assertEquals("a_b_c_d", AuthUtil.logSafe("a\r\nb\tc d").replace("__", "_"));
        assertFalse(AuthUtil.logSafe("x\n[User] action=delete target=admin by=root").contains("\n"),
                "줄바꿈이 남으면 가짜 감사 로그 줄을 만들 수 있다");
        String longValue = "a".repeat(500);
        assertTrue(AuthUtil.logSafe(longValue).length() <= 201, "긴 값을 자르지 않았다");
        assertEquals("42", AuthUtil.logSafe(42));
    }

    // ── 헬퍼 ─────────────────────────────────────────────

    private static boolean isChangeHandler(Method m) {
        return m.isAnnotationPresent(PostMapping.class)
                || m.isAnnotationPresent(PutMapping.class)
                || m.isAnnotationPresent(DeleteMapping.class);
    }

    private static String key(Class<?> c, Method m) {
        return c.getSimpleName() + "#" + m.getName();
    }

    private static boolean isKnownHandler(String key) {
        for (Class<?> c : CONTROLLERS) {
            for (Method m : c.getDeclaredMethods()) {
                if (isChangeHandler(m) && key(c, m).equals(key)) return true;
            }
        }
        return false;
    }

    private static String read(Path p) throws IOException {
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }

    /**
     * 메서드 선언부터 본문 끝 '}' 까지(주석은 지운 원문). 구조(선언 찾기·괄호 균형)는 문자열·문자·주석을 공백으로 지운
     * 사본에서 잡고, 같은 위치의 '주석만 지운' 사본을 잘라 돌려준다 — 로그 문구(문자열)는 남고 주석 속 by= 는 빠진다.
     * 같은 이름의 선언이 둘 이상이면(오버로드) 어느 쪽이 핸들러인지 모르므로 실패시킨다.
     */
    static String methodBody(String src, String name) {
        String code = blank(src, false);
        String noComments = blank(src, true);
        Matcher m = Pattern.compile("(?m)^[ \\t]*(?:public|protected|private)\\b[^;={}()]*\\b"
                + Pattern.quote(name) + "\\s*\\(").matcher(code);
        List<Integer> starts = new ArrayList<>();
        while (m.find()) starts.add(m.end() - 1);   // '(' 위치
        if (starts.size() != 1) {
            throw new AssertionError("메서드 선언을 하나로 특정하지 못했다(" + starts.size() + "건): " + name);
        }
        int open = starts.get(0);
        int close = match(code, open, '(', ')');
        int brace = code.indexOf('{', close);
        int semi = code.indexOf(';', close);
        if (brace < 0 || (semi >= 0 && semi < brace)) {
            throw new AssertionError("본문이 없는 선언이다(추상·인터페이스?): " + name);
        }
        int end = match(code, brace, '{', '}');
        return noComments.substring(open, end + 1);
    }

    private static int match(String code, int from, char o, char c) {
        int depth = 0;
        for (int i = from; i < code.length(); i++) {
            char ch = code.charAt(i);
            if (ch == o) depth++;
            else if (ch == c && --depth == 0) return i;
        }
        throw new AssertionError("괄호 짝을 찾지 못했다: " + o + c + " @" + from);
    }

    private static String stripComments(String src) {
        return blank(src, true);
    }

    /**
     * 같은 길이의 사본 — 주석은 항상 공백으로, 문자열·문자 리터럴은 {@code keepStrings} 가 false 일 때만 공백으로 바꾼다.
     * 줄바꿈은 그대로 둬 줄 단위 정규식({@code (?m)^})이 원문과 같은 줄을 본다.
     */
    static String blank(String src, boolean keepStrings) {
        StringBuilder out = new StringBuilder(src.length());
        int n = src.length();
        int i = 0;
        while (i < n) {
            char ch = src.charAt(i);
            char next = i + 1 < n ? src.charAt(i + 1) : '\0';
            if (ch == '/' && next == '/') {
                while (i < n && src.charAt(i) != '\n') { out.append(' '); i++; }
            } else if (ch == '/' && next == '*') {
                int end = src.indexOf("*/", i + 2);
                end = end < 0 ? n : end + 2;
                for (; i < end; i++) out.append(src.charAt(i) == '\n' ? '\n' : ' ');
            } else if (ch == '"' || ch == '\'') {
                int start = i;
                i++;
                while (i < n && src.charAt(i) != ch && src.charAt(i) != '\n') {
                    i += src.charAt(i) == '\\' ? 2 : 1;
                }
                i = Math.min(i + 1, n);   // 닫는 따옴표 포함
                for (int k = start; k < i; k++) {
                    char sc = src.charAt(k);
                    out.append(keepStrings || k == start || k == i - 1 ? sc : (sc == '\n' ? '\n' : ' '));
                }
            } else {
                out.append(ch);
                i++;
            }
        }
        return out.toString();
    }
}
