package com.heapdump.analyzer.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 보안 조치 S1-009 (2026-12-13) — 설정값의 줄바꿈·역슬래시로 application.properties 에 다른 줄을 만들지 못한다.
 * 값은 properties 형식으로 이스케이프하고, 다시 읽으면 원래 값이 나와야 한다.
 */
class PropertiesLinesTest {

    private static Properties load(List<String> lines) throws Exception {
        Properties p = new Properties();
        p.load(new StringReader(String.join("\n", lines)));
        return p;
    }

    private static final List<String> FILE = List.of(
            "# 주석은 그대로",
            "llm.api.url=http://old",
            "mat.cli.path=/opt/genspark/webapp_dump/bin/mat/ParseHeapDump.sh",
            "rag.elasticsearch.index=old-index",
            "");

    @Test
    @DisplayName("줄바꿈이 든 값은 새 속성 줄을 만들지 않고, 다시 읽으면 원래 값 그대로다")
    void newlineCannotInjectProperty() throws Exception {
        String evil = "http://x\nmat.cli.path=/tmp/evil.sh\r\nother=1";
        Map<String, String> u = new LinkedHashMap<>();
        u.put("llm.api.url", evil);
        List<String> out = PropertiesLines.replaceValues(FILE, u);

        assertEquals(FILE.size(), out.size(), "줄 수가 늘면 안 된다");
        Properties p = load(out);
        assertEquals("/opt/genspark/webapp_dump/bin/mat/ParseHeapDump.sh", p.getProperty("mat.cli.path"));
        assertEquals(evil, p.getProperty("llm.api.url"));
        assertFalse(p.containsKey("other"));
    }

    @Test
    @DisplayName("역슬래시로 끝나는 값이 다음 줄을 삼키지 않는다")
    void trailingBackslashDoesNotSwallowNextLine() throws Exception {
        Map<String, String> u = Map.of("llm.api.url", "C:\\path\\");
        Properties p = load(PropertiesLines.replaceValues(FILE, u));
        assertEquals("C:\\path\\", p.getProperty("llm.api.url"));
        assertEquals("/opt/genspark/webapp_dump/bin/mat/ParseHeapDump.sh", p.getProperty("mat.cli.path"));
    }

    @Test
    @DisplayName("제어 문자·앞 공백·유니코드 줄 구분자도 한 줄 안에서 왕복한다")
    void otherControlCharsRoundTrip() throws Exception {
        String v = "  a\tb\u0000c\u0085d\u2028e\fg 한글";
        Properties p = load(PropertiesLines.replaceValues(FILE, Map.of("rag.elasticsearch.index", v)));
        assertEquals(v, p.getProperty("rag.elasticsearch.index"));
    }

    @Test
    @DisplayName("일반 값은 파일 모양이 종전과 같고, 대상이 아닌 줄·주석은 그대로다")
    void plainValuesUnchanged() {
        Map<String, String> u = Map.of("llm.api.url", "https://api.example.com/v1?x=1&y=2", "rag.elasticsearch.index", "");
        List<String> out = PropertiesLines.replaceValues(FILE, u);
        assertEquals("# 주석은 그대로", out.get(0));
        assertEquals("llm.api.url=https://api.example.com/v1?x=1&y=2", out.get(1));
        assertEquals("mat.cli.path=/opt/genspark/webapp_dump/bin/mat/ParseHeapDump.sh", out.get(2));
        assertEquals("rag.elasticsearch.index=", out.get(3));
    }

    @Test
    @DisplayName("application.properties 를 쓰는 곳은 모두 PropertiesLines 를 거친다(줄을 직접 이어 붙이지 않는다)")
    void writersUseEscaping() throws Exception {
        for (String f : List.of(
                "src/main/java/com/heapdump/analyzer/service/HeapDumpAnalyzerService.java",
                "src/main/java/com/heapdump/analyzer/controller/HeapSystemApiController.java")) {
            String src = Files.readString(Path.of(f));
            assertTrue(src.contains("PropertiesLines.updateFile("), f + " 가 이스케이프 없이 쓴다");
            Matcher m = Pattern.compile("entry\\.getKey\\(\\)\\s*\\+\\s*\"=\"\\s*\\+\\s*entry\\.getValue\\(\\)").matcher(src);
            assertFalse(src.contains("Files.write(propsFile"), f + " 가 제자리에 쓴다 — 디스크가 차면 파일이 잘린다(S6-003)");
            assertFalse(m.find(), f + " 에 key=value 를 그대로 잇는 코드가 남아 있다");
        }
    }
}
