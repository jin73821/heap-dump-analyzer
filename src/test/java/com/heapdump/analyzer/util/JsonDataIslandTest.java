package com.heapdump.analyzer.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 보안 조사 S3-003 — 데이터 섬({@code <script type="application/json">})에 싣는 JSON 은 {@code < > &} 를 남기지 않는다.
 * 종전 {@code </} → {@code <\/} 치환만으로는 {@code <!--<script>} 한 줄(서버 시리즈 이름·GC 로그 원문 첫 줄)이
 * 브라우저를 이중 이스케이프 상태로 보내 대시보드 탐지 현황·GC 결과 화면 전체를 삼켰다.
 */
class JsonDataIslandTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @Test
    @DisplayName("꺾쇠·앰퍼샌드가 남지 않고, 다시 읽은 JSON 값은 원래와 같다")
    void escapesAndRoundTrips() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", "<!--<script>");
        m.put("note", "</script><b>x</b> & a>b");
        m.put("ko", "탐지 서버 — 정상");
        m.put("list", List.of("<", ">", "&", "&amp;"));
        String raw = MAPPER.writeValueAsString(m);
        String esc = JsonDataIsland.escape(raw);

        assertFalse(esc.contains("<") || esc.contains(">") || esc.contains("&"), esc);
        assertTrue(esc.contains("\\u003c!--\\u003cscript\\u003e"), esc);
        assertTrue(esc.contains("탐지 서버 — 정상"), "다른 문자는 그대로");
        JsonNode before = MAPPER.readTree(raw);
        JsonNode after = MAPPER.readTree(esc);
        assertEquals(before, after, "JSON.parse 결과가 같아야 화면이 그대로 그린다");
        assertEquals("<!--<script>", after.get("name").asText());
    }

    @Test
    @DisplayName("바꿀 글자가 없으면 같은 문자열을 돌려주고, null 은 'null'")
    void noChangeAndNull() {
        String s = "{\"a\":[1,2,\"x\"]}";
        assertSame(s, JsonDataIsland.escape(s));
        assertEquals("null", JsonDataIsland.escape(null));
        assertEquals("null", JsonDataIsland.escape("null"));
    }
}
