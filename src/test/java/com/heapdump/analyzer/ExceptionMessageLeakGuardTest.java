package com.heapdump.analyzer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 넓은 catch 에서 예외 문구를 로그 밖으로 내보내지 않는다 (보안 조치 S6-006).
 * {@code IOException} 문구에는 절대경로가, DB 예외에는 SQL 이 들어 있다 — {@code util/PublicErrors} 를 거칠 것.
 */
class ExceptionMessageLeakGuardTest {

    private static final Set<String> BROAD = Set.of("Exception", "IOException", "RuntimeException", "Throwable");
    private static final Pattern CATCH = Pattern.compile("catch\\s*\\(\\s*(?:final\\s+)?([\\w.|\\s]+?)\\s+(\\w+)\\s*\\)\\s*\\{");
    private static final Pattern LOG = Pattern.compile("\\b(?:logger|log)\\.\\w+\\((?:\"(?:[^\"\\\\]|\\\\.)*\"|[^;\"])*\\);");

    /** 응답으로 나가지 않거나 ADMIN 에게만 보이는 것. 늘리기 전에 {@code PublicErrors} 로 바꿀 수 없는지 볼 것. */
    private static final List<String> ALLOWED = List.of(
            "HeapAnalyzerApplication.java|content = \"(마커 읽기 실패",          // 기동 로그
            "HeapDumpConfig.java|gdbCliStatusMessage =",                         // 기동 점검 상태
            "EmbeddingService.java|throw new RuntimeException(\"[\"",            // 호출자가 forViewer 로 낸다
            "HeapDumpAnalyzerService.java|String saveErrMsg = saveEx.toString()", // 다음 줄 로그 전용
            "LlmConfigService.java|result.put(\"error\", e.getClass().getSimpleName()", // 연결 시험(ADMIN 전용 API)
            "PromptSecurityClient.java|.warn(",                                  // 로그(체인 호출)
            "AesEncryptor.java|e.getClass().getSimpleName() + (e.getMessage()"); // 명령행 도구·로그

    @Test
    @DisplayName("src/main/java — 넓은 catch 의 getMessage()/toString() 은 로그에만 쓴다")
    void noRawMessageOutsideLogs() throws IOException {
        List<String> bad = new ArrayList<>();
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path p : files.filter(f -> f.toString().endsWith(".java")).sorted().toList()) {
                for (String line : leaks(Files.readString(p))) {
                    String hit = p.getFileName() + "|" + line;
                    if (ALLOWED.stream().noneMatch(a -> matches(hit, a))) bad.add(hit);
                }
            }
        }
        assertTrue(bad.isEmpty(), "예외 문구를 그대로 내보낸다 — PublicErrors 를 쓸 것:\n  " + String.join("\n  ", bad));
    }

    @Test
    @DisplayName("검사기 자체 확인 — 응답에 실은 것만 잡고 로그·좁은 예외는 잡지 않는다")
    void scannerWorks() {
        assertEquals(1, leaks("try { a(); } catch (IOException e) { m.put(\"error\", \"실패: \" + e.getMessage()); }").size());
        assertEquals(1, leaks("try { a(); } catch (IllegalStateException | IOException e) { r = e.toString(); }").size());
        assertEquals(1, leaks("try { a(); } catch (Exception e) { if (x) { logger.warn(\"a; {\", e.getMessage()); } r = e.getMessage(); }").size());
        assertEquals(0, leaks("try { a(); } catch (Exception e) { logger.warn(\"a; {}\", e.getMessage()); }").size());
        assertEquals(0, leaks("try { a(); } catch (IllegalArgumentException e) { r = e.getMessage(); }").size());
        assertEquals(0, leaks("try { a(); } catch (Exception e) { r = PublicErrors.only(logger, \"실패\", e); }").size());
    }

    private static boolean matches(String hit, String allowed) {
        int i = allowed.indexOf('|');
        return hit.startsWith(allowed.substring(0, i + 1)) && hit.contains(allowed.substring(i + 1));
    }

    private static List<String> leaks(String src) {
        List<String> out = new ArrayList<>();
        Matcher m = CATCH.matcher(src);
        while (m.find()) {
            boolean broad = Arrays.stream(m.group(1).split("\\|")).map(t -> t.strip().replaceAll(".*\\.", "")).anyMatch(BROAD::contains);
            if (!broad) continue;
            String body = LOG.matcher(src.substring(m.end(), blockEnd(src, m.end()))).replaceAll("");
            Matcher use = Pattern.compile("\\b" + m.group(2) + "\\.(?:getMessage|toString)\\(\\)").matcher(body);
            int lastLine = -1;
            while (use.find()) {
                int s = body.lastIndexOf('\n', use.start()) + 1, e = body.indexOf('\n', use.end());
                if (s == lastLine) continue;
                lastLine = s;
                out.add(body.substring(s, e < 0 ? body.length() : e).strip());
            }
        }
        return out;
    }

    /** 문자열·문자 리터럴 안의 중괄호는 세지 않는다. */
    private static int blockEnd(String s, int from) {
        int depth = 1, i = from;
        while (i < s.length() && depth > 0) {
            char c = s.charAt(i);
            if (c == '"' || c == '\'') {
                int j = i + 1;
                while (j < s.length() && s.charAt(j) != c && s.charAt(j) != '\n') j += s.charAt(j) == '\\' ? 2 : 1;
                i = j + 1;
                continue;
            }
            if (c == '{') depth++;
            else if (c == '}') depth--;
            i++;
        }
        return Math.max(from, i - 1);
    }
}
