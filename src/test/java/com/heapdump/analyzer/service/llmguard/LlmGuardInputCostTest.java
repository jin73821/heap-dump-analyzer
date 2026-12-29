package com.heapdump.analyzer.service.llmguard;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/** S8-002(함정 146) — 카드번호를 나열한 글 한 건이 CPU 를 오래 잡지 않고, 상한을 넘는 글은 점검 전에 거부된다. */
class LlmGuardInputCostTest {

    /** 고치기 전 구현(전부 비교) — 판정이 그대로인지 견주는 기준이다. */
    private static List<Boolean> demotedByFullComparison(List<Hit> local) {
        List<Boolean> out = new ArrayList<>();
        for (Hit h : local) {
            boolean inner = false;
            if (h.replacement != null) {
                for (Hit o : local) {
                    if (o == h || o.replacement == null) continue;
                    if (o.replStart <= h.replStart && h.replEnd <= o.replEnd && (o.end - o.start) > (h.end - h.start)) {
                        inner = true;
                        break;
                    }
                }
            }
            out.add(inner);
        }
        return out;
    }

    @Test
    @DisplayName("포함된 일치 낮추기 — 무작위 입력에서 전부 비교한 결과·순서와 같다")
    void sameResultAsFullComparison() {
        Random rnd = new Random(20261224);
        int demoted = 0;
        for (int k = 0; k < 50_000; k++) {
            List<Hit> local = new ArrayList<>();
            for (int i = rnd.nextInt(9); i > 0; i--) {
                int s = rnd.nextInt(20), e = s + 1 + rnd.nextInt(12);
                int rs = s + rnd.nextInt(e - s), re = rs + 1 + rnd.nextInt(e - rs);
                local.add(new Hit(null, s, e, rs, re, rnd.nextInt(5) == 0 ? null : "x"));
            }
            List<Hit> out = new ArrayList<>();
            BuiltinDetectors.dropContained(local, out);
            List<Boolean> expected = demotedByFullComparison(local);
            assertEquals(local.size(), out.size());
            for (int i = 0; i < local.size(); i++) {
                Hit h = local.get(i), o = out.get(i);
                if (!expected.get(i)) { assertSame(h, o); continue; }
                demoted++;
                assertNull(o.replacement);
                assertEquals(List.of(h.start, h.end, h.start, h.start), List.of(o.start, o.end, o.replStart, o.replEnd));
            }
        }
        assertTrue(demoted > 1000, "포함 관계가 충분히 나와야 의미가 있다: " + demoted);
    }

    @Test
    @DisplayName("일치 20만 건도 금방 끝난다 — 전부 비교하면 400억 번이다")
    void manyHitsStayFast() {
        List<Hit> local = new ArrayList<>();
        for (int i = 0; i < 200_000; i++) local.add(new Hit(null, i * 17, i * 17 + 16, i * 17, i * 17 + 16, "x"));
        List<Hit> out = new ArrayList<>();
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> BuiltinDetectors.dropContained(local, out));
        assertEquals(local, out);
    }

    @Test
    @DisplayName("길이 상한 — 딱 상한이면 점검하고, 한 글자라도 넘으면 토큰 없이 거부한다")
    void limitBoundary() {
        LlmGuardService s = GuardTestSupport.defaults();
        String tail = " 주민 900101-1234567";
        String atLimit = "가".repeat(LlmGuardService.MAX_INPUT_CHARS - tail.length()) + tail;
        assertEquals(InputVerdict.Kind.BLOCK, s.checkText("u", atLimit, null).kind(), "상한까지는 끝부분도 본다");

        InputVerdict v = s.checkText("u", "가" + atLimit, null);
        assertEquals(InputVerdict.Kind.TOO_LONG, v.kind());
        assertFalse(v.passes());
        assertNull(v.ackToken());
        assertEquals("INPUT_TOO_LONG", v.toJsonError().get("errorCode"));
        assertTrue(String.valueOf(v.toJsonError().get("error")).contains("20만 자"));
    }

    @Test
    @DisplayName("길이 상한 — 메시지와 텍스트 첨부를 합쳐서 센다, 이미지 본문은 세지 않는다")
    void limitCountsAttachments() {
        LlmGuardService s = GuardTestSupport.defaults();
        String half = "a".repeat(LlmGuardService.MAX_INPUT_CHARS / 2);
        String data = java.util.Base64.getEncoder().encodeToString(half.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        List<Map<String, String>> msgs = List.of(Map.of("role", "user", "content", half));
        assertEquals(InputVerdict.Kind.TOO_LONG, s.checkInput("u", msgs,
                List.of(Map.of("name", "a.txt", "mediaType", "text/plain", "data", data)), null).kind());
        assertEquals(InputVerdict.Kind.ALLOW, s.checkInput("u", msgs,
                List.of(Map.of("name", "a.png", "mediaType", "image/png", "data", data)), null).kind());
    }

    @Test
    @DisplayName("입력 점검이 꺼져 있으면 상한도 보지 않는다 — 점검 비용이 없다")
    void noLimitWhenDisabled() {
        LlmGuardService s = GuardTestSupport.defaults();
        s.setSettings(false, true, true);
        assertTrue(s.checkText("u", "a".repeat(LlmGuardService.MAX_INPUT_CHARS + 1), null).passes());
    }
}
