package com.heapdump.analyzer.controller;

import com.heapdump.analyzer.service.HeapDumpAnalyzerService;
import com.heapdump.analyzer.util.PersistOutcome;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 설정을 파일에 쓰지 못했으면 성공으로만 응답하지 않는다 (보안 조치 S6-003). */
class SettingsPersistOutcomeTest {

    private static MockMvc mvc(Class<?> controller, boolean persisted) throws Exception {
        HeapDumpAnalyzerService svc = Mockito.mock(HeapDumpAnalyzerService.class,
                inv -> inv.getMethod().getReturnType() == boolean.class ? (Object) persisted : Mockito.RETURNS_DEFAULTS.answer(inv));
        Constructor<?> c = controller.getConstructors()[0];
        Object[] args = Stream.of(c.getParameterTypes())
                .map(t -> t == HeapDumpAnalyzerService.class ? svc : Mockito.mock(t, Mockito.RETURNS_DEFAULTS)).toArray();
        return MockMvcBuilders.standaloneSetup(c.newInstance(args)).build();
    }

    private static MockHttpServletRequestBuilder req(String url, String body) {
        MockHttpServletRequestBuilder b = post(url);
        return body == null || body.isEmpty() ? b : b.contentType(MediaType.APPLICATION_JSON).content(body.replace('\'', '"'));
    }

    @ParameterizedTest(name = "{1}")
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "HeapSystemApiController | /api/settings/two-factor?mode=otp |",
            "HeapSystemApiController | /api/settings/two-factor/admin-policy?policy=enforce |",
            "HeapSystemApiController | /api/settings/two-factor/sso | {'endpointUrl':'https://x'}",
            "HeapSystemApiController | /api/settings/password-policy?expiryDays=90&adminExempt=false |",
            "HeapSystemApiController | /api/settings/account-lockout?enabled=true&threshold=5&adminExempt=false |",
            "HeapSystemApiController | /api/settings/client-ip?enabled=false |",
            "HeapSystemApiController | /api/settings/concurrent-login?enabled=true |",
            "HeapSystemApiController | /api/settings/session-timeout?minutes=30 |",
            "HeapSystemApiController | /api/settings/max-upload-size?bytes=1073741824 |",
            "HeapSystemApiController | /api/settings/allow-all-extensions?enabled=false |",
            "HeapSystemApiController | /api/settings/unreachable?enabled=true |",
            "HeapSystemApiController | /api/settings/compress?enabled=true |",
            "HeapAiApiController | /api/llm/enabled?enabled=true |",
            "HeapAiApiController | /api/llm/config | {'provider':'claude','apiUrl':'https://x','model':'m','sslVerify':true}",
            "HeapAiApiController | /api/llm/apikey | {'apiKey':'k'}",
            "HeapAiApiController | /api/llm/ratelimit | {'enabled':true}",
            "HeapAiApiController | /api/llm/file-attach?enabled=true |",
            "HeapAiApiController | /api/settings/rag/chunking | {'enabled':true}",
            "HeapAiApiController | /api/settings/rag | {'url':'http://x','chromaUrl':'http://y'}",
            "ServerController | /api/servers/scp-temp-dir | {'tempDir':'/tmp'}",
    })
    void reported(String controller, String url, String body) throws Exception {
        Class<?> c = Class.forName("com.heapdump.analyzer.controller." + controller);
        mvc(c, false).perform(req(url, body)).andExpect(status().isOk())
                .andExpect(jsonPath("$.persisted").value(false))
                .andExpect(jsonPath("$.warning").value(PersistOutcome.WARNING));
        mvc(c, true).perform(req(url, body)).andExpect(status().isOk())
                .andExpect(jsonPath("$.persisted").value(true))
                .andExpect(jsonPath("$.warning").doesNotExist());
    }

    @Test
    @DisplayName("설정 setter 의 결과를 버리는 컨트롤러가 없다 — 새 설정도 저장 실패를 알려야 한다")
    void noControllerDropsTheResult() throws Exception {
        List<String> setters = new ArrayList<>();
        for (Method m : HeapDumpAnalyzerService.class.getDeclaredMethods()) {
            if (m.getReturnType() == boolean.class && (m.getName().startsWith("set") || m.getName().equals("persistRuntimeSettings"))) setters.add(m.getName());
        }
        assertTrue(setters.size() >= 30, setters.toString());
        Pattern dropped = Pattern.compile("(?m)^\\s*analyzerService\\.(" + String.join("|", setters) + ")\\(");
        List<String> hits = new ArrayList<>();
        try (Stream<Path> files = Files.list(Path.of("src/main/java/com/heapdump/analyzer/controller"))) {
            for (Path f : files.toList()) {
                Matcher m = dropped.matcher(Files.readString(f, StandardCharsets.UTF_8));
                while (m.find()) hits.add(f.getFileName() + ": " + m.group(1));
            }
        }
        assertEquals(List.of(), hits);
    }

    @Test
    @DisplayName("설정 화면은 저장 결과를 확인하는 헬퍼로 알린다")
    void screensUseHelper() throws Exception {
        for (String f : new String[]{"settings", "llm-settings", "rag-settings", "index"}) {
            assertTrue(Files.readString(Path.of("src/main/resources/templates/" + f + ".html")).contains("Common.savedToast(d"), f);
        }
        String users = Files.readString(Path.of("src/main/resources/templates/admin/users.html"));
        assertEquals(8 + 1, users.split("settingSaved\\(", -1).length - 1, "설정 탭 저장 8곳 + 정의");
        assertEquals(5 + 1, users.split("accountChanged\\(", -1).length - 1, "계정 변경 5곳 + 정의");
    }
}
