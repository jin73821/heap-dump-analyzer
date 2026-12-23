package com.heapdump.analyzer.config;

import com.heapdump.analyzer.controller.HeapSystemApiController;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.heapdump.analyzer.service.HeapDumpAnalyzerService;
import org.mockito.Mockito;
import com.heapdump.analyzer.service.SessionTimeoutEnforcer;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 세션 무동작 만료 시간 — 분 단위, 10분~6시간 (2026-12-19, 보안 조치 S2-006).
 *
 * <p>고정하는 것: 허용값과 기본 30분, 옛 settings.json(시간 단위) 이어받기, properties 표기, 설정 화면 선택지와 서버 허용값이 같다.
 */
class SessionTimeoutPolicyTest {

    @Test
    @DisplayName("허용값은 10·20·30분과 1~6시간, 기본 30분 — 그 밖은 거부")
    void allowedValues() {
        assertEquals(List.of(10, 20, 30, 60, 120, 180, 240, 300, 360), SessionTimeoutPolicy.ALLOWED_MINUTES);
        assertEquals(30, SessionTimeoutPolicy.DEFAULT_MINUTES);
        assertTrue(SessionTimeoutPolicy.isAllowed(SessionTimeoutPolicy.DEFAULT_MINUTES));
        for (int bad : new int[]{-1, 0, 1, 5, 9, 15, 45, 90, 361, 420, 1440}) {
            assertThrows(IllegalArgumentException.class, () -> SessionTimeoutPolicy.validate(bad), "거부해야 한다: " + bad);
        }
        assertEquals(10, SessionTimeoutPolicy.validate(10));
        assertEquals(360, SessionTimeoutPolicy.validate(360));
    }

    @Test
    @DisplayName("settings.json 복원 — 새 키 우선, 없으면 옛 시간 키 × 60(운영 3시간 → 180분), 틀린 값은 null")
    void restore() {
        assertEquals(30, SessionTimeoutPolicy.restoreMinutes(Map.of("sessionTimeoutMinutes", 30)));
        assertEquals(180, SessionTimeoutPolicy.restoreMinutes(Map.of("sessionTimeoutHours", 3)));
        assertEquals(20, SessionTimeoutPolicy.restoreMinutes(Map.of("sessionTimeoutMinutes", 20, "sessionTimeoutHours", 3)));
        assertEquals(360, SessionTimeoutPolicy.restoreMinutes(Map.of("sessionTimeoutMinutes", 45, "sessionTimeoutHours", 6)),
                "새 키가 틀리면 옛 키로 넘어간다");
        assertNull(SessionTimeoutPolicy.restoreMinutes(Map.of("sessionTimeoutMinutes", 45)));
        assertNull(SessionTimeoutPolicy.restoreMinutes(Map.of("sessionTimeoutHours", 7)));
        assertNull(SessionTimeoutPolicy.restoreMinutes(Map.of("sessionTimeoutMinutes", "30")));
        assertNull(SessionTimeoutPolicy.restoreMinutes(Map.of("sessionTimeoutMinutes", 30.5)));
        assertNull(SessionTimeoutPolicy.restoreMinutes(Map.of()));
        assertNull(SessionTimeoutPolicy.restoreMinutes(null));
    }

    @Test
    @DisplayName("properties 값은 Spring Duration 으로 읽히는 분 표기, 사람이 읽는 표기는 분·시간")
    void formats() {
        for (int m : SessionTimeoutPolicy.ALLOWED_MINUTES) {
            String v = SessionTimeoutPolicy.toPropertyValue(m);
            assertEquals(Duration.ofMinutes(m), org.springframework.boot.convert.DurationStyle.detectAndParse(v), v);
        }
        assertEquals("10분", SessionTimeoutPolicy.label(10));
        assertEquals("30분", SessionTimeoutPolicy.label(30));
        assertEquals("1시간", SessionTimeoutPolicy.label(60));
        assertEquals("3시간", SessionTimeoutPolicy.label(180));
    }

    @Test
    @DisplayName("설정 화면 선택지 = 서버 허용값, 저장 요청은 minutes 로 보낸다")
    void settingsTemplateMatchesPolicy() throws Exception {
        String html = Files.readString(Paths.get("src/main/resources/templates/settings.html"), StandardCharsets.UTF_8);
        int start = html.indexOf("id=\"sessionTimeoutSelect\"");
        assertTrue(start > 0, "선택 상자가 없다");
        String select = html.substring(start, html.indexOf("</select>", start));
        List<Integer> options = new ArrayList<>();
        Matcher m = Pattern.compile("<option value=\"(\\d+)\"").matcher(select);
        while (m.find()) options.add(Integer.parseInt(m.group(1)));
        assertEquals(SessionTimeoutPolicy.ALLOWED_MINUTES, options);
        assertTrue(html.contains("/api/settings/session-timeout?minutes="), "저장 요청이 분 단위가 아니다");
        assertTrue(html.contains("d.sessionTimeoutMinutes"), "현재 값을 분 단위 키로 읽어야 한다");
        assertFalse(html.contains("sessionTimeoutHours"), "옛 시간 단위 키가 남아 있다");
    }

    @Test
    @DisplayName("설정 API — 줄이면 열린 세션도 줄이고(관리자 자기 세션 포함) 몇 개인지 알린다, 늘리면 새 세션부터, 허용값 밖은 400, 옛 hours 는 × 60")
    void endpoint() throws Exception {
        HeapDumpAnalyzerService svc = Mockito.mock(HeapDumpAnalyzerService.class);
        int[] current = {180};
        Mockito.when(svc.getSessionTimeoutMinutes()).thenAnswer(inv -> current[0]);
        Mockito.doAnswer(inv -> { current[0] = SessionTimeoutPolicy.validate(inv.getArgument(0)); return true; })
                .when(svc).setSessionTimeoutMinutes(Mockito.anyInt());
        SessionTimeoutEnforcer enforcer = Mockito.mock(SessionTimeoutEnforcer.class);
        Constructor<?> ctor = HeapSystemApiController.class.getConstructors()[0];
        Object[] args = new Object[ctor.getParameterCount()];
        Class<?>[] types = ctor.getParameterTypes();
        for (int i = 0; i < args.length; i++) {
            if (types[i] == HeapDumpAnalyzerService.class) args[i] = svc;
            else if (types[i] == SessionTimeoutEnforcer.class) args[i] = enforcer;
            else args[i] = Mockito.mock(types[i]);
        }
        MockMvc mvc = MockMvcBuilders.standaloneSetup(ctor.newInstance(args)).build();
        MockHttpSession adminSession = new MockHttpSession();

        // 180 → 30: 줄임 — 관리자 세션을 넘기고, 줄인 수를 알린다
        Mockito.when(enforcer.onChanged(Mockito.eq(30), Mockito.any())).thenReturn(4);
        mvc.perform(post("/api/settings/session-timeout").param("minutes", "30").session(adminSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sessionTimeoutMinutes").value(30))
                .andExpect(jsonPath("$.cappedSessions").value(4))
                .andExpect(jsonPath("$.persisted").value(true))
                .andExpect(jsonPath("$.warning").doesNotExist())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("30분")))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("열려 있는 세션에도 바로 적용했습니다(4개 단축)")));
        Mockito.verify(svc).setSessionTimeoutMinutes(30);
        Mockito.verify(enforcer).onChanged(Mockito.eq(30), Mockito.same(adminSession));

        // 허용값 밖·값 없음 → 400, 열린 세션은 건드리지 않는다
        mvc.perform(post("/api/settings/session-timeout").param("minutes", "45")).andExpect(status().isBadRequest());
        mvc.perform(post("/api/settings/session-timeout")).andExpect(status().isBadRequest());
        Mockito.verify(enforcer, Mockito.times(1)).onChanged(Mockito.anyInt(), Mockito.any());

        // 30 → 20 인데 DB 실패(-1) — 1분 안에 적용된다고 알린다
        Mockito.when(enforcer.onChanged(Mockito.eq(20), Mockito.any())).thenReturn(-1);
        mvc.perform(post("/api/settings/session-timeout").param("minutes", "20"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("1분 안에")));

        // 20 → 180(옛 화면의 hours=3): 늘림 — 새로 로그인하는 세션부터
        mvc.perform(post("/api/settings/session-timeout").param("hours", "3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sessionTimeoutMinutes").value(180))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("새로 로그인하는 세션부터")));
        Mockito.verify(enforcer).onChanged(Mockito.eq(180), Mockito.any());
    }
}
