package com.heapdump.analyzer.controller;

import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.service.HeapDumpAnalyzerService;
import com.heapdump.analyzer.service.promptsecurity.FakePromptSecurity;
import com.heapdump.analyzer.service.promptsecurity.PromptSecurityService;
import com.heapdump.analyzer.service.promptsecurity.PsMode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Prompt Security 관리 API — APP-ID 는 응답에 마스킹만, 마스킹 문자열을 돌려보내도 바뀌지 않고, 형식 오류는 400.
 */
class PromptSecurityAdminControllerTest {

    private FakePromptSecurity fake;
    private PromptSecurityService ps;
    private HeapDumpAnalyzerService analyzer;
    private MockMvc mvc;
    private final UsernamePasswordAuthenticationToken admin = new UsernamePasswordAuthenticationToken(
            "admin", "x", List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));

    @BeforeEach
    void setUp() throws Exception {
        fake = new FakePromptSecurity();
        ps = new PromptSecurityService(new HeapDumpConfig(), null);
        analyzer = Mockito.mock(HeapDumpAnalyzerService.class);
        Mockito.when(analyzer.setPromptSecuritySettings(any())).thenAnswer(inv -> {
            ps.apply(inv.getArgument(0));
            return true;
        });
        mvc = MockMvcBuilders.standaloneSetup(new PromptSecurityAdminController(ps, analyzer)).build();
    }

    @AfterEach
    void tearDown() {
        ps.shutdown();
        fake.close();
    }

    private String save(String json) throws Exception {
        return mvc.perform(post("/api/admin/prompt-security/settings").principal(admin)
                        .contentType(MediaType.APPLICATION_JSON).content(json))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private String full(String extra) {
        return "{\"enabled\":true,\"protectUrl\":\"" + fake.protectUrl() + "\","
                + "\"fileUrl\":\"" + fake.fileUrl() + "\",\"checkPrompt\":true,\"checkResponse\":true,\"checkFile\":true,"
                + "\"failOpen\":true,\"connectTimeoutSeconds\":3,\"readTimeoutSeconds\":10,\"fileMaxWaitSeconds\":180,"
                + "\"filePolicyName\":\"\",\"sslVerify\":true" + extra + "}";
    }

    @Test
    @DisplayName("클래스에 ADMIN 전용 @PreAuthorize 가 있다(/api/admin/** 매처와 겹쳐 둔다)")
    void adminOnly() {
        PreAuthorize pa = PromptSecurityAdminController.class.getAnnotation(PreAuthorize.class);
        assertNotNull(pa);
        assertEquals("hasRole('ADMIN')", pa.value());
    }

    @Test
    @DisplayName("APP-ID 없이 사용 켜기 → 400 NO_APP_ID, 적용하지 않음")
    void enableNeedsAppId() throws Exception {
        String r = save(full(""));
        assertTrue(r.contains("NO_APP_ID"), r);
        Mockito.verify(analyzer, Mockito.never()).setPromptSecuritySettings(any());
        assertFalse(ps.isEnabled());
    }

    @Test
    @DisplayName("저장 → 응답·조회에 APP-ID 원문이 없고 마스킹만, 마스킹 문자열을 돌려보내면 유지")
    void saveMasksAppId() throws Exception {
        String r = save(full(",\"appId\":\"internal-app-id-0123456789\""));
        assertTrue(r.contains("\"active\":true"), r);
        assertFalse(r.contains("internal-app-id"), "응답에 APP-ID 원문이 있다");
        assertTrue(r.contains("****6789"), r);

        // 화면이 마스킹 값을 그대로 보내도 새 값으로 받지 않는다
        save(full(",\"appId\":\"****6789\""));
        mvc.perform(get("/api/admin/prompt-security/settings").principal(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.appIdSet").value(true))
                .andExpect(jsonPath("$.appIdMasked").value("****6789"));

        // 사용 중 지우기는 거부, 끈 뒤에는 지울 수 있다
        assertTrue(save(full(",\"clearAppId\":true")).contains("NO_APP_ID"));
        save(full(",\"clearAppId\":true").replace("\"enabled\":true", "\"enabled\":false"));
        assertFalse(ps.isAppIdSet());
    }

    @Test
    @DisplayName("형식 오류(문자열 boolean·http 아닌 URL·상한 초과)는 400 INVALID_SETTINGS")
    void invalid() throws Exception {
        assertTrue(save("{\"enabled\":\"yes\"}").contains("INVALID_SETTINGS"));
        assertTrue(save(full(",\"appId\":\"a\"").replace(fake.protectUrl(), "file:///etc/passwd")).contains("INVALID_SETTINGS"));
        assertTrue(save(full(",\"appId\":\"a\"").replace("\"fileMaxWaitSeconds\":180", "\"fileMaxWaitSeconds\":600"))
                .contains("INVALID_SETTINGS"));
        Mockito.verify(analyzer, Mockito.never()).setPromptSecuritySettings(any());
    }

    @Test
    @DisplayName("모드는 조회만 — 본문에 mode 가 있으면 400, 바뀌지 않는다")
    void modeIsReadOnly() throws Exception {
        assertTrue(save("{\"mode\":\"PROTECT\"}").contains("INVALID_SETTINGS"));
        Mockito.verify(analyzer, Mockito.never()).setPromptSecuritySettings(any());
        assertEquals(PsMode.DETECT, ps.getMode());
        mvc.perform(get("/api/admin/prompt-security/settings").principal(admin))
                .andExpect(jsonPath("$.mode").value("DETECT"));
    }

    @Test
    @DisplayName("연결 시험 — 저장 전 폼 값(URL·APP-ID)으로 호출하고 결과를 돌려준다")
    void testEndpoint() throws Exception {
        fake.protect = c -> FakePromptSecurity.modify(c, "masked");
        mvc.perform(post("/api/admin/prompt-security/test").principal(admin).contentType(MediaType.APPLICATION_JSON)
                        .content(full(",\"appId\":\"form-app-id\",\"text\":\"hello\"")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.action").value("modify"))
                .andExpect(jsonPath("$.modifiedText").value("masked"));
        assertEquals("form-app-id", fake.calls.get(0).appId);
        assertFalse(ps.isEnabled(), "시험은 저장하지 않는다");

        mvc.perform(post("/api/admin/prompt-security/test").principal(admin).contentType(MediaType.APPLICATION_JSON)
                        .content(full("")))
                .andExpect(jsonPath("$.errorCode").value("NO_APP_ID"));
    }

    @Test
    @DisplayName("감사 로그용 변경 항목 — APP-ID 는 이름만")
    void changedFieldsHasNoValues() {
        PromptSecurityService.Settings a = ps.currentSettings();
        PromptSecurityService.Settings b = ps.currentSettings();
        b.failOpen = !a.failOpen;
        b.appId = "secret-value";
        List<String> ch = PromptSecurityAdminController.changedFields(a, b);
        assertEquals(List.of("appId", "failOpen"), ch);
        assertFalse(ch.toString().contains("secret-value"));
    }

    private String test(String json) throws Exception {
        return mvc.perform(post("/api/admin/prompt-security/test").principal(admin).contentType(MediaType.APPLICATION_JSON)
                .content(json)).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("서버가 바뀌면 저장·시험 모두 저장된 APP-ID 를 쓰지 않는다 — 새 서버로 요청이 가지 않는다(S8-010)")
    void serverChangeNeedsAppId() throws Exception {
        save(full(",\"appId\":\"stored-app-id\""));
        try (FakePromptSecurity other = new FakePromptSecurity()) {
            String moved = full("").replace(fake.protectUrl(), other.protectUrl());
            assertTrue(test(moved).contains("PS_APP_ID_REENTRY_REQUIRED"));
            assertTrue(save(moved).contains("PS_APP_ID_REENTRY_REQUIRED"));
            assertTrue(save(moved.replace("\"enabled\":true", "\"enabled\":false")).contains("PS_APP_ID_REENTRY_REQUIRED"), "꺼 둔 채 주소만 바꾸는 우회");
            assertTrue(save(full("").replace(fake.fileUrl(), other.fileUrl())).contains("PS_APP_ID_REENTRY_REQUIRED"), "파일 검사 주소로도 APP-ID 가 간다");
            assertTrue(test(full(",\"appId\":\"****p-id\"").replace(fake.protectUrl(), other.protectUrl())).contains("PS_APP_ID_REENTRY_REQUIRED"), "마스킹 문자열은 새 값이 아니다");
            assertTrue(other.calls.isEmpty(), "저장된 APP-ID 가 다른 서버로 갔다");
            assertEquals(fake.protectUrl(), ps.getProtectUrl());
            assertEquals(fake.fileUrl(), ps.getFileUrl());

            // 새 APP-ID 를 함께 주면 시험·저장 모두 된다
            String typed = full(",\"appId\":\"new-app-id\"").replace(fake.protectUrl(), other.protectUrl());
            assertTrue(test(typed).contains("\"success\":true"));
            assertEquals("new-app-id", other.calls.get(0).appId);
            assertTrue(save(typed).contains("\"success\":true"));
            assertEquals(other.protectUrl(), ps.getProtectUrl());
        }
    }

    @Test
    @DisplayName("같은 서버 안에서 경로만 바꾸거나 다른 항목·사용 토글만 바꿀 때는 APP-ID 를 묻지 않는다")
    void sameServerKeepsAppId() throws Exception {
        save(full(",\"appId\":\"stored-app-id\""));
        assertTrue(save(full("").replace("/api/protect", "/v2/protect")).contains("\"success\":true"));
        assertTrue(save("{\"enabled\":false}").contains("\"success\":true"));
        assertTrue(save("{\"failOpen\":false}").contains("\"success\":true"));
        assertTrue(ps.isAppIdSet());
        assertTrue(save(full(",\"clearAppId\":true").replace("\"enabled\":true", "\"enabled\":false")
                .replace(fake.protectUrl(), "http://other.example/api/protect")).contains("\"success\":true"), "지우면서 바꾸는 것은 된다");
    }
}
