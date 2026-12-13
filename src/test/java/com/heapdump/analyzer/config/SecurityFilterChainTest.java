package com.heapdump.analyzer.config;

import com.heapdump.analyzer.service.CustomUserDetailsService;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.DefaultCsrfToken;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.security.web.csrf.XorCsrfTokenRequestAttributeHandler;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.net.URI;
import java.util.List;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 실제 {@link SecurityConfig} 필터 체인을 태우는 보안 조치 회귀 테스트 (2026-12-12).
 *
 * <p>컨트롤러는 같은 경로의 더미로 바꿔 끼우고(서비스·DB 없음), 세션에 인증 정보·CSRF 토큰을 직접 넣는다. 토큰은 운영과 같은
 * {@link XorCsrfTokenRequestAttributeHandler} 로 가린 값을 보낸다.
 * <ul>
 *   <li>S1-004 — /api/** 의 상태 변경 메서드도 CSRF 토큰이 있어야 한다(종전엔 면제).</li>
 *   <li>S1-008 — 퍼센트 인코딩 경로(/api/%73ettings/…)도 CSRF 를 피하지 못한다.</li>
 *   <li>S1-002 — scp-temp-dir·mat/heap 변경과 RAG 코퍼스 내보내기는 ADMIN 전용.</li>
 *   <li>S1-003 — 열기만 해도 작업이 시작되는 GET(SSE)은 토큰을 요구한다. 헤더 또는 _csrf 쿼리.</li>
 *   <li>S1-010 — multipart 는 업로드 엔드포인트에서, 완전 인증된 사용자만. 본문을 읽기 전에 거른다.</li>
 * </ul>
 */
@SpringJUnitWebConfig(SecurityFilterChainTest.TestConfig.class)
class SecurityFilterChainTest {

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @Import({SecurityConfig.class, DummyEndpoints.class, com.heapdump.analyzer.service.EndedSessionRegistry.class})
    static class TestConfig {
        @Bean
        CustomUserDetailsService customUserDetailsService() {
            return Mockito.mock(CustomUserDetailsService.class);
        }

        @Bean
        TwoFactorAuthenticationSuccessHandler twoFactorAuthenticationSuccessHandler() {
            return Mockito.mock(TwoFactorAuthenticationSuccessHandler.class);
        }
    }

    /** 운영 컨트롤러와 같은 경로 — 도달하면 "ok" 를 돌려준다. */
    @RestController
    static class DummyEndpoints {
        @PostMapping("/api/files/bulk-delete") String bulkDelete() { return "ok"; }
        @PostMapping("/api/settings/compress") String compress() { return "ok"; }
        @PostMapping("/api/servers/scp-temp-dir") String scpTempDir() { return "ok"; }
        @PostMapping("/api/servers/scan-interval") String scanInterval() { return "ok"; }
        @GetMapping("/api/mat/heap") String matHeapGet() { return "ok"; }
        @PostMapping("/api/mat/heap") String matHeapPost() { return "ok"; }
        @PostMapping("/api/results/clear") String resultsClear() { return "ok"; }
        @GetMapping("/history") String historyPage() { return "ok"; }
        @GetMapping("/api/system/status") String systemStatus() { return "ok"; }
        @PostMapping("/api/cache/clear") String cacheClear() { return "ok"; }
        @GetMapping("/api/settings/rag/learning/export") String learningExport() { return "ok"; }
        @GetMapping("/api/settings/rag/knowledge/export") String knowledgeExport() { return "ok"; }
        @GetMapping("/api/settings/rag/learning/docs") String learningDocs() { return "ok"; }
        @GetMapping("/api/settings/rag/knowledge/docs") String knowledgeDocs() { return "ok"; }
        @GetMapping("/api/settings/rag/knowledge/docs/{id}") String knowledgeDoc(@PathVariable Long id) { return "ok"; }
        @GetMapping("/analyze/progress/{filename:.+}") String analyzeProgress(@PathVariable String filename) { return "ok"; }
        @GetMapping("/core-dump/analyze-progress/{filename:.+}") String coreProgress(@PathVariable String filename) { return "ok"; }
        @GetMapping("/api/servers/{id}/transfer/stream") String transfer(@PathVariable Long id) { return "ok"; }
        @GetMapping("/api/dominator-refs/{filename:.+}") String domRefs(@PathVariable String filename) { return "ok"; }
        @GetMapping("/api/dominator-refs/status/{filename:.+}") String domStatus(@PathVariable String filename) { return "ok"; }
        @GetMapping("/api/class-instances/{filename:.+}") String classInstances(@PathVariable String filename) { return "ok"; }
        @GetMapping("/api/history/{filename:.+}") String history(@PathVariable String filename) { return "ok"; }
        @PostMapping("/api/upload") String upload() { return "ok"; }
        @PostMapping("/api/account-requests") String accountRequest() { return "ok"; }
    }

    @Autowired WebApplicationContext wac;

    MockMvc mvc;

    @BeforeEach
    void setUp() {
        Filter chain = wac.getBean("springSecurityFilterChain", Filter.class);
        mvc = MockMvcBuilders.webAppContextSetup(wac).addFilters(chain).build();
    }

    // ── 세션·토큰 준비 ──────────────────────────────────────────

    private static final String RAW_TOKEN = "11111111-2222-3333-4444-555555555555";

    /** role 이 null 이면 익명 세션(토큰만 있음). */
    private static MockHttpSession session(String role) {
        MockHttpSession s = new MockHttpSession();
        if (role != null) {
            UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(
                    "sectest-" + role.toLowerCase(), null, List.of(new SimpleGrantedAuthority("ROLE_" + role)));
            s.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, new SecurityContextImpl(auth));
        }
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setSession(s);
        new HttpSessionCsrfTokenRepository().saveToken(
                new DefaultCsrfToken("X-CSRF-TOKEN", "_csrf", RAW_TOKEN), r, new MockHttpServletResponse());
        return s;
    }

    /** 화면이 meta 로 받는 것과 같은 가린(XOR) 토큰. */
    private static String maskedToken() {
        MockHttpServletRequest r = new MockHttpServletRequest();
        new XorCsrfTokenRequestAttributeHandler().handle(r, new MockHttpServletResponse(),
                () -> new DefaultCsrfToken("X-CSRF-TOKEN", "_csrf", RAW_TOKEN));
        return ((CsrfToken) r.getAttribute(CsrfToken.class.getName())).getToken();
    }

    private static MockHttpServletRequestBuilder withToken(MockHttpServletRequestBuilder b) {
        return b.header("X-CSRF-TOKEN", maskedToken());
    }

    // ── S2-002 후속 — 계정 변경으로 끊긴 세션의 이유 안내 ─────────────

    @Nested
    @DisplayName("S2-002 후속 — 끊긴 세션은 일반 만료 대신 이유를 알린다")
    class EndedSessionNotice {

        /** 쿠키로 온 세션 ID(저장소에는 없음 — 지워진 세션). */
        private org.springframework.test.web.servlet.request.RequestPostProcessor staleCookie(String id) {
            return r -> { r.setRequestedSessionId(id); r.setRequestedSessionIdValid(false); return r; };
        }

        @Test
        @DisplayName("API: 401 의 code 는 SESSION_EXPIRED 그대로, ended 코드와 사용자 지정 문구를 싣는다")
        void apiCarriesReason() throws Exception {
            wac.getBean(com.heapdump.analyzer.service.EndedSessionRegistry.class).remember("dead-role", "role");

            mvc.perform(get("/api/system/status").with(staleCookie("dead-role")))
                    .andExpect(status().isUnauthorized())
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code").value("SESSION_EXPIRED"))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.ended").value("role"))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.error")
                            .value("계정의 역할이 변경되었습니다. 재로그인 하세요."));
        }

        @Test
        @DisplayName("화면: /login?ended=코드 로 보낸다. 토큰 없는 API·폼 POST(CSRF 실패 경로)도 이유를 알린다")
        void pageRedirectsWithReason() throws Exception {
            wac.getBean(com.heapdump.analyzer.service.EndedSessionRegistry.class).remember("dead-off", "disabled");

            mvc.perform(get("/history").with(staleCookie("dead-off")))
                    .andExpect(status().isFound())
                    .andExpect(redirectedUrl("/login?ended=disabled"));
            mvc.perform(post("/api/files/bulk-delete").with(staleCookie("dead-off")))
                    .andExpect(status().isUnauthorized())
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.ended").value("disabled"));
            // 화면 폼 제출(토큰도 세션과 함께 사라짐 → CSRF 실패 경로) — 일반 '세션이 만료됐습니다' 대신 이유로
            mvc.perform(post("/history/delete/a.hprof").with(staleCookie("dead-off")))
                    .andExpect(status().isFound())
                    .andExpect(redirectedUrl("/login?ended=disabled"));
        }

        @Test
        @DisplayName("모르는 세션·쿠키 없음은 종전 그대로 — 일반 만료 문구·/login")
        void unknownStaysGeneric() throws Exception {
            mvc.perform(get("/api/system/status").with(staleCookie("dead-unknown")))
                    .andExpect(status().isUnauthorized())
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.ended").doesNotExist())
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.error")
                            .value("로그인 세션이 만료되었습니다. 다시 로그인해 주세요."));
            mvc.perform(get("/history"))
                    .andExpect(status().isFound())
                    .andExpect(redirectedUrl("/login"));
        }
    }

    // ── S1-004 · S1-008 ─────────────────────────────────────────

    @Nested
    @DisplayName("S1-004·S1-008 — /api/** 상태 변경은 경로 표기와 무관하게 CSRF 토큰이 필요하다")
    class CsrfEverywhere {

        @Test
        @DisplayName("일반 USER 작업(파일 일괄 삭제)도 토큰 없으면 401, 있으면 통과 — 종전엔 면제")
        void userActionNeedsToken() throws Exception {
            mvc.perform(post("/api/files/bulk-delete").session(session("USER")))
                    .andExpect(status().isUnauthorized());
            mvc.perform(withToken(post("/api/files/bulk-delete")).session(session("USER")))
                    .andExpect(status().isOk()).andExpect(content().string("ok"));
        }

        @Test
        @DisplayName("/api/%73ettings/… — 인가는 settings(ADMIN) 규칙, CSRF 도 보호(종전엔 원문 URI 비교로 면제)")
        void percentEncodedPathIsProtected() throws Exception {
            mvc.perform(post(URI.create("/api/%73ettings/compress")).session(session("ADMIN")))
                    .andExpect(status().isUnauthorized());
            mvc.perform(withToken(post(URI.create("/api/%73ettings/compress"))).session(session("ADMIN")))
                    .andExpect(status().isOk());
            mvc.perform(withToken(post(URI.create("/api/%73ettings/compress"))).session(session("USER")))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("비인증 계정 신청도 토큰이 필요하다(로그인 화면이 meta 토큰을 싣는다)")
        void anonymousSignupNeedsToken() throws Exception {
            mvc.perform(post("/api/account-requests").session(session(null))
                            .contentType(MediaType.APPLICATION_JSON).content("{}"))
                    .andExpect(status().isUnauthorized());
            mvc.perform(withToken(post("/api/account-requests")).session(session(null))
                            .contentType(MediaType.APPLICATION_JSON).content("{}"))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("다른 세션의 토큰은 통하지 않는다")
        void tokenIsSessionBound() throws Exception {
            MockHttpSession other = new MockHttpSession();
            UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(
                    "sectest-user", null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
            other.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, new SecurityContextImpl(auth));
            MockHttpServletRequest r = new MockHttpServletRequest();
            r.setSession(other);
            new HttpSessionCsrfTokenRepository().saveToken(
                    new DefaultCsrfToken("X-CSRF-TOKEN", "_csrf", "99999999-0000-0000-0000-000000000000"), r,
                    new MockHttpServletResponse());
            mvc.perform(withToken(post("/api/files/bulk-delete")).session(other))
                    .andExpect(status().isUnauthorized());
        }
    }

    // ── S1-002 ──────────────────────────────────────────────────

    @Nested
    @DisplayName("S1-002 — 설정 변경 2건과 RAG 코퍼스 내보내기는 ADMIN 전용")
    class AdminOnly {

        @Test
        @DisplayName("scp 임시 디렉터리 변경 — USER 403, ADMIN 통과(같은 묶음 scan-interval 과 같게)")
        void scpTempDir() throws Exception {
            mvc.perform(withToken(post("/api/servers/scp-temp-dir")).session(session("USER")))
                    .andExpect(status().isForbidden());
            mvc.perform(withToken(post("/api/servers/scan-interval")).session(session("USER")))
                    .andExpect(status().isForbidden());
            mvc.perform(withToken(post("/api/servers/scp-temp-dir")).session(session("ADMIN")))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("MAT 힙 변경 — POST 는 ADMIN, GET 조회는 USER 허용")
        void matHeap() throws Exception {
            mvc.perform(withToken(post("/api/mat/heap")).session(session("USER")))
                    .andExpect(status().isForbidden());
            mvc.perform(withToken(post("/api/mat/heap")).session(session("ADMIN")))
                    .andExpect(status().isOk());
            mvc.perform(get("/api/mat/heap").session(session("USER")))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("전체 분석 결과 삭제(Clear All Results) — USER 403, ADMIN 통과 (S2-001)")
        void clearAllResults() throws Exception {
            // {경로, 첫 글자를 퍼센트 인코딩한 같은 경로} — 디코딩 전 경로로 규칙을 비껴가지 못하는지도 본다
            String[][] paths = {{"/api/results/clear", "/api/%72esults/clear"}, {"/api/cache/clear", "/api/%63ache/clear"}};
            for (String[] p : paths) {
                mvc.perform(withToken(post(p[0])).session(session("USER")))
                        .andExpect(status().isForbidden());
                mvc.perform(withToken(post(URI.create(p[1]))).session(session("USER")))
                        .andExpect(status().isForbidden());
                mvc.perform(withToken(post(p[0])).session(session("ADMIN")))
                        .andExpect(status().isOk());
            }
        }

        @Test
        @DisplayName("RAG 코퍼스 내보내기·지식 본문 — USER 는 GET·HEAD 모두 403, 목록은 USER 도 조회")
        void ragCorpusExport() throws Exception {
            mvc.perform(get("/api/settings/rag/learning/export").session(session("USER")))
                    .andExpect(status().isForbidden());
            mvc.perform(head("/api/settings/rag/learning/export").session(session("USER")))
                    .andExpect(status().isForbidden());
            mvc.perform(get("/api/settings/rag/knowledge/export").session(session("USER")))
                    .andExpect(status().isForbidden());
            mvc.perform(get("/api/settings/rag/knowledge/docs/7").session(session("USER")))
                    .andExpect(status().isForbidden());
            mvc.perform(get("/api/settings/rag/learning/export").session(session("ADMIN")))
                    .andExpect(status().isOk());
            mvc.perform(get("/api/settings/rag/learning/docs").session(session("USER")))
                    .andExpect(status().isOk());
            mvc.perform(get("/api/settings/rag/knowledge/docs").session(session("USER")))
                    .andExpect(status().isOk());
        }
    }

    // ── S1-003 ──────────────────────────────────────────────────

    @Nested
    @DisplayName("S1-003 — 작업을 시작하는 GET 은 CSRF 토큰을 요구한다")
    class StateChangingGet {

        @Test
        @DisplayName("분석 시작 SSE — 토큰 없으면 로그인 화면(error=expired), _csrf 쿼리면 통과(EventSource)")
        void analyzeProgress() throws Exception {
            mvc.perform(get("/analyze/progress/a.hprof").session(session("USER")))
                    .andExpect(status().isFound()).andExpect(redirectedUrl("/login?error=expired"));
            mvc.perform(head("/analyze/progress/a.hprof").session(session("USER")))
                    .andExpect(status().isFound());
            mvc.perform(get("/analyze/progress/a.hprof").param("_csrf", maskedToken()).session(session("USER")))
                    .andExpect(status().isOk());
            mvc.perform(get("/core-dump/analyze-progress/core.1").session(session("USER")))
                    .andExpect(status().isFound());
            mvc.perform(get("/core-dump/analyze-progress/core.1").param("_csrf", maskedToken()).session(session("USER")))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("원격 전송·MAT 단독 쿼리 SSE — 토큰 없으면 401, 헤더면 통과")
        void apiSse() throws Exception {
            mvc.perform(get("/api/servers/3/transfer/stream").param("remotePath", "/x").session(session("USER")))
                    .andExpect(status().isUnauthorized());
            mvc.perform(get("/api/servers/3/transfer/stream").param("remotePath", "/x")
                            .param("_csrf", maskedToken()).session(session("USER")))
                    .andExpect(status().isOk());
            mvc.perform(get("/api/dominator-refs/a.hprof").session(session("USER")))
                    .andExpect(status().isUnauthorized());
            mvc.perform(withToken(get("/api/dominator-refs/a.hprof")).session(session("USER")))
                    .andExpect(status().isOk());
            mvc.perform(get("/api/class-instances/a.hprof").session(session("USER")))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("조회 GET(사전계산 상태 폴링·이력)은 토큰 없이 그대로")
        void plainGetUntouched() throws Exception {
            mvc.perform(get("/api/dominator-refs/status/a.hprof").session(session("USER")))
                    .andExpect(status().isOk());
            mvc.perform(get("/api/history/a.hprof").session(session("USER")))
                    .andExpect(status().isOk());
        }
    }

    // ── S1-010 ──────────────────────────────────────────────────

    @Nested
    @DisplayName("S1-010 — multipart 는 업로드 엔드포인트에서 완전 인증된 사용자만")
    class Multipart {

        private MockHttpServletRequestBuilder multipartTo(String path) {
            return post(path).contentType("multipart/form-data; boundary=XyZ")
                    .content("--XyZ\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.hprof\"\r\n\r\nAAAA\r\n--XyZ--\r\n");
        }

        @Test
        @DisplayName("익명의 POST /login multipart → 415 (CsrfFilter 가 본문을 파싱하기 전)")
        void anonymousLoginMultipart() throws Exception {
            mvc.perform(multipartTo("/login").session(session(null)))
                    .andExpect(status().isUnsupportedMediaType());
        }

        @Test
        @DisplayName("익명의 업로드 → 401, OTP 대기(PRE_AUTH) → 401, USER(토큰) → 통과")
        void uploadRequiresFullAuth() throws Exception {
            mvc.perform(multipartTo("/api/upload").session(session(null)))
                    .andExpect(status().isUnauthorized());
            mvc.perform(withToken(multipartTo("/api/upload")).session(session("PRE_AUTH")))
                    .andExpect(status().isUnauthorized());
            mvc.perform(withToken(multipartTo("/api/upload")).session(session("USER")))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("업로드가 아닌 API 에 multipart → USER 라도 415")
        void nonUploadMultipart() throws Exception {
            mvc.perform(withToken(multipartTo("/api/files/bulk-delete")).session(session("USER")))
                    .andExpect(status().isUnsupportedMediaType());
        }
    }
}
