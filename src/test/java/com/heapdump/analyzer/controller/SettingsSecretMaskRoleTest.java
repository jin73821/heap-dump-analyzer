package com.heapdump.analyzer.controller;

import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.service.AiInsightManager;
import com.heapdump.analyzer.service.ChromaSearchService;
import com.heapdump.analyzer.service.EmbeddingService;
import com.heapdump.analyzer.service.HeapDumpAnalyzerService;
import com.heapdump.analyzer.service.LlmConfigService;
import com.heapdump.analyzer.service.LlmRateLimitService;
import com.heapdump.analyzer.service.RagConfigService;
import com.heapdump.analyzer.service.RagKnowledgeExportService;
import com.heapdump.analyzer.service.RagService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 설정 조회 API 의 시크릿 마스킹은 ADMIN 응답에만 (보안 조사 S5-006, 2026-12-21).
 *
 * <p>{@code GET /api/settings}·{@code GET /api/settings/rag} 는 USER 도 부른다(설정 화면 읽기 전용).
 * USER 응답에는 설정 여부({@code …Set})·정상 여부({@code …Healthy})만 남고 마스킹 문자열({@code …Masked})은 빠진다.
 */
class SettingsSecretMaskRoleTest {

    private LlmConfigService llmConfig;
    private RagConfigService ragConfig;
    private HeapAiApiController aiController;
    private HeapSystemApiController systemController;

    private static Authentication auth(String role) {
        return new UsernamePasswordAuthenticationToken("u-" + role, "n/a",
                List.of(new SimpleGrantedAuthority("ROLE_" + role)));
    }

    @BeforeEach
    void setUp() {
        HeapDumpAnalyzerService analyzer = Mockito.mock(HeapDumpAnalyzerService.class);
        Mockito.when(analyzer.getHeapDumpDirectory()).thenReturn("/nonexistent-s5-006");
        llmConfig = Mockito.mock(LlmConfigService.class);
        ragConfig = Mockito.mock(RagConfigService.class);

        Mockito.when(analyzer.getMatCliPath()).thenReturn("/opt/mat/ParseHeapDump.sh");
        Mockito.when(analyzer.getMatCliStatusMessage()).thenReturn("not found at: /opt/mat/ParseHeapDump.sh");
        Mockito.when(llmConfig.getLlmApiUrl()).thenReturn("https://llm.internal/v1");
        Mockito.when(llmConfig.isLlmApiKeySet()).thenReturn(true);
        Mockito.when(llmConfig.isLlmApiKeyHealthy()).thenReturn(true);
        Mockito.when(llmConfig.getLlmApiKeyMasked()).thenReturn("****LLMK");

        Mockito.when(ragConfig.isRagPasswordSet()).thenReturn(true);
        Mockito.when(ragConfig.isRagPasswordHealthy()).thenReturn(true);
        Mockito.when(ragConfig.getRagPasswordMasked()).thenReturn("****");
        Mockito.when(ragConfig.isRagApiKeySet()).thenReturn(true);
        Mockito.when(ragConfig.isRagApiKeyHealthy()).thenReturn(true);
        Mockito.when(ragConfig.getRagApiKeyMasked()).thenReturn("****ESKY");
        Mockito.when(ragConfig.isRagEmbeddingApiKeySet()).thenReturn(true);
        Mockito.when(ragConfig.isRagEmbeddingApiKeyHealthy()).thenReturn(true);
        Mockito.when(ragConfig.getRagEmbeddingApiKeyMasked()).thenReturn("****EMBK");
        Mockito.when(ragConfig.isRagChromaTokenSet()).thenReturn(true);
        Mockito.when(ragConfig.isRagChromaTokenHealthy()).thenReturn(true);
        Mockito.when(ragConfig.getRagChromaTokenMasked()).thenReturn("****CHRT");

        aiController = new HeapAiApiController(
                analyzer, llmConfig, Mockito.mock(LlmRateLimitService.class), ragConfig,
                Mockito.mock(AiInsightManager.class), Mockito.mock(HeapDumpConfig.class),
                Mockito.mock(RagService.class), Mockito.mock(EmbeddingService.class),
                Mockito.mock(ChromaSearchService.class), Mockito.mock(RagKnowledgeExportService.class),
                Mockito.mock(com.heapdump.analyzer.service.llmguard.LlmGuardService.class),
                new com.heapdump.analyzer.service.promptsecurity.PromptSecurityService(new com.heapdump.analyzer.config.HeapDumpConfig(), null));

        com.heapdump.analyzer.service.DbHealthService dbHealth = Mockito.mock(com.heapdump.analyzer.service.DbHealthService.class);
        Mockito.when(dbHealth.snapshot()).thenReturn(new com.heapdump.analyzer.service.DbHealthService.Snapshot(
                false, "Connection refused: 10.0.0.9:3306", java.time.Instant.now(), java.time.Instant.now()));
        systemController = new HeapSystemApiController(
                analyzer, llmConfig, Mockito.mock(LlmRateLimitService.class), Mockito.mock(HeapDumpConfig.class),
                Mockito.mock(org.springframework.boot.jdbc.autoconfigure.DataSourceProperties.class),
                Mockito.mock(javax.sql.DataSource.class),
                Mockito.mock(com.heapdump.analyzer.service.TwoFactorConfigService.class),
                Mockito.mock(com.heapdump.analyzer.service.PasswordPolicyConfigService.class),
                Mockito.mock(com.heapdump.analyzer.service.AccountLockPolicyConfigService.class),
                Mockito.mock(com.heapdump.analyzer.service.ClientIpConfigService.class),
                Mockito.mock(com.heapdump.analyzer.service.ConcurrentLoginConfigService.class),
                dbHealth,
                Mockito.mock(com.heapdump.analyzer.service.SessionTimeoutEnforcer.class));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> sub(Map<String, Object> m, String key) {
        return (Map<String, Object>) m.get(key);
    }

    @Test
    @DisplayName("RAG 설정 — USER 응답에는 마스킹 문자열이 없고 설정·정상 여부만 있다")
    void ragSettingsHideMasksFromUser() {
        Map<String, Object> res = aiController.getRagSettings(auth("USER")).getBody();

        for (String k : List.of("passwordMasked", "apiKeyMasked")) assertFalse(res.containsKey(k), k);
        assertFalse(sub(res, "embedding").containsKey("apiKeyMasked"));
        assertFalse(sub(res, "chroma").containsKey("tokenMasked"));

        assertEquals(true, res.get("passwordSet"));
        assertEquals(true, res.get("apiKeyHealthy"));
        assertEquals(true, sub(res, "embedding").get("apiKeySet"));
        assertEquals(true, sub(res, "chroma").get("tokenSet"));
    }

    @Test
    @DisplayName("RAG 설정 — ADMIN 응답에는 마스킹 문자열이 그대로 있다")
    void ragSettingsKeepMasksForAdmin() {
        Map<String, Object> res = aiController.getRagSettings(auth("ADMIN")).getBody();

        assertEquals("****", res.get("passwordMasked"));
        assertEquals("****ESKY", res.get("apiKeyMasked"));
        assertEquals("****EMBK", sub(res, "embedding").get("apiKeyMasked"));
        assertEquals("****CHRT", sub(res, "chroma").get("tokenMasked"));
    }

    @Test
    @DisplayName("일반 설정 — LLM 키 마스킹은 ADMIN 에게만, USER 는 apiKeySet 만")
    void generalSettingsHideLlmMaskFromUser() {
        Map<String, Object> user = sub(systemController.getSettings(auth("USER")).getBody(), "llm");
        assertFalse(user.containsKey("apiKeyMasked"));
        assertEquals(true, user.get("apiKeySet"));

        Map<String, Object> admin = sub(systemController.getSettings(auth("ADMIN")).getBody(), "llm");
        assertEquals("****LLMK", admin.get("apiKeyMasked"));
    }

    @Test
    @DisplayName("인증 정보가 없으면 USER 와 같이 가린다")
    void missingAuthIsTreatedAsUser() {
        Map<String, Object> res = aiController.getRagSettings(null).getBody();
        assertFalse(res.containsKey("apiKeyMasked"));
        assertTrue(res.containsKey("apiKeySet"));
    }

    @Test
    @DisplayName("일반 설정 — 주소·경로·계정·버전·2차 인증 정책은 ADMIN 응답에만(S6-009)")
    void generalSettingsHideInternalsFromUser() {
        Map<String, Object> user = systemController.getSettings(auth("USER")).getBody();
        for (String k : List.of("heapDumpDirectory", "twoFactor")) assertFalse(user.containsKey(k), k);
        for (String k : List.of("host", "port", "database", "username", "version")) assertFalse(sub(user, "database").containsKey(k), k);
        assertTrue(sub(user, "database").containsKey("connected"));
        assertFalse(sub(user, "system").containsKey("javaVersion"));
        assertFalse(sub(user, "llm").containsKey("apiUrl"));
        assertEquals("Not available", sub(user, "mat").get("statusMessage"));
        assertFalse(String.valueOf(user).contains("/opt/mat"), String.valueOf(user));
        assertFalse(String.valueOf(systemController.getSettings(null).getBody()).contains("llm.internal"));

        Map<String, Object> admin = systemController.getSettings(auth("ADMIN")).getBody();
        for (String k : List.of("heapDumpDirectory", "twoFactor")) assertTrue(admin.containsKey(k), k);
        assertTrue(sub(admin, "database").containsKey("username"));
        assertTrue(sub(admin, "system").containsKey("javaVersion"));
        assertEquals("/opt/mat/ParseHeapDump.sh", sub(admin, "mat").get("path"));
        assertEquals("https://llm.internal/v1", sub(admin, "llm").get("apiUrl"));
    }

    @Test
    @DisplayName("상태 API — DB 오류 원문은 ADMIN 에게만, USER 는 끊김 여부만(S6-009)")
    void statusHidesDbErrorFromUser() {
        Map<String, Object> user = systemController.getSystemStatus(auth("USER")).getBody();
        assertEquals(false, user.get("dbUp"));
        assertFalse(user.containsKey("dbError"));
        assertTrue(String.valueOf(systemController.getSystemStatus(auth("ADMIN")).getBody().get("dbError")).contains("10.0.0.9"));
    }
}
