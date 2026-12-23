package com.heapdump.analyzer.service;

import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.service.LlmConfigService.ApiKeyReentryRequiredException;
import com.heapdump.analyzer.service.llmguard.LlmGuardService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mockito;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** LLM API 주소의 서버를 바꾸면 저장된 키를 그대로 쓰지 못한다 (보안 조치 S5-015). */
class LlmApiUrlKeyBindingTest {

    private static final String OLD = "https://api.example.com/v1/chat/completions";
    private static final String OTHER = "https://evil.example.net/v1/chat/completions";

    private LlmConfigService llm;

    @BeforeEach
    void setUp() {
        llm = new LlmConfigService(Mockito.mock(HeapDumpConfig.class), Mockito.mock(LlmRateLimitService.class),
                Mockito.mock(LlmGuardService.class));
        llm.setLlmConfig("custom", OLD, "m1", 1000, 1000);
        llm.setLlmApiKey("stored-key-0123456789");
    }

    @Test
    @DisplayName("서버가 바뀌는데 새 키가 없으면 거부하고 아무것도 바꾸지 않는다")
    void rejectsServerChangeWithoutKey() {
        for (String key : new String[]{null, "", "  "}) {
            assertThrows(ApiKeyReentryRequiredException.class,
                    () -> llm.setLlmConfig("gpt", OTHER, "m2", 2000, 2000, key));
        }
        assertEquals(OLD, llm.getLlmApiUrl());
        assertEquals("custom", llm.getLlmProvider());
        assertEquals("m1", llm.getLlmModel());
        assertEquals("stored-key-0123456789", llm.getLlmApiKey());
    }

    @Test
    @DisplayName("새 키를 함께 주면 주소와 키가 같이 바뀐다")
    void acceptsServerChangeWithKey() {
        llm.setLlmConfig("custom", OTHER, "m1", 1000, 1000, " new-key-9876543210 ");
        assertEquals(OTHER, llm.getLlmApiUrl());
        assertEquals("new-key-9876543210", llm.getLlmApiKey());
    }

    @Test
    @DisplayName("같은 서버의 경로·모델만 바꾸거나 저장된 키가 없으면 그대로 저장된다")
    void sameServerOrNoKeyIsFree() {
        llm.setLlmConfig("custom", "https://API.example.com:443/other/path", "m2", 1000, 1000, null);
        assertEquals("m2", llm.getLlmModel());
        assertEquals("stored-key-0123456789", llm.getLlmApiKey());

        llm.setLlmApiKey("");
        llm.setLlmConfig("custom", OTHER, "m2", 1000, 1000, null);
        assertEquals(OTHER, llm.getLlmApiUrl());
    }

    @ParameterizedTest
    @CsvSource({
            "http://api.example.com/v1",                 // 평문으로 내림
            "https://api.example.com:8443/v1",           // 다른 포트
            "https://api.example.com.evil.net/v1",       // 접미 위장
            "https://api.example.com@evil.net/v1",       // userinfo 위장
            "not-a-url"
    })
    @DisplayName("프로토콜·포트·위장 호스트·해석 불가는 다른 서버로 본다")
    void differentServers(String url) {
        assertThrows(ApiKeyReentryRequiredException.class, () -> llm.setLlmConfig("custom", url, "m1", 1000, 1000, null));
    }

    @Test
    @DisplayName("호출부는 주소를 키보다 먼저 읽고, 연결에 그 값을 쓴다 — 진행 중 변경으로 '새 주소 + 옛 키' 가 되지 않게")
    void callersSnapshotUrlBeforeKey() throws Exception {
        String src = Files.readString(Path.of("src/main/java/com/heapdump/analyzer/service/LlmConfigService.java"));
        int keys = count(src, "final String apiKey = usableApiKey\\(\\);");
        assertTrue(keys >= 5);
        assertEquals(keys, count(src, "final String apiUrl = llmApiUrl;[^\\n]*\\n\\s*final String apiKey = usableApiKey\\(\\);"));
        assertEquals(0, count(src, "normalizeChatCompletionsUrl\\(llmApiUrl\\)"));
    }

    private static int count(String s, String regex) {
        Matcher m = Pattern.compile(regex).matcher(s);
        int n = 0;
        while (m.find()) n++;
        return n;
    }
}
