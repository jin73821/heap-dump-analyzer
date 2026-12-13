package com.heapdump.analyzer.config;

import com.heapdump.analyzer.service.CustomUserDetailsService;
import com.heapdump.analyzer.service.LoginHistoryRecorder;
import com.heapdump.analyzer.service.PasswordPolicyConfigService;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AccountStatusUserDetailsChecker;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.authentication.InternalAuthenticationServiceException;
import org.springframework.security.authentication.LockedException;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.csrf.InvalidCsrfTokenException;
import org.springframework.security.web.csrf.MissingCsrfTokenException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.DispatcherTypeRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

@Configuration
@EnableMethodSecurity
public class SecurityConfig {

    private static final Logger logger = LoggerFactory.getLogger(SecurityConfig.class);

    private final CustomUserDetailsService userDetailsService;
    private final TwoFactorAuthenticationSuccessHandler twoFactorSuccessHandler;
    /** 계정 변경으로 끊은 세션의 이유 — 미인증 진입점이 일반 만료 대신 알린다(S2-002 후속). */
    private final com.heapdump.analyzer.service.EndedSessionRegistry endedSessions;
    /** 세션 쿠키 Secure(application.properties 로만 정한다) — CSRF 실패 로그에 원인 안내를 붙이는 데만 쓴다(함정 105). */
    private final boolean secureCookie;

    public SecurityConfig(CustomUserDetailsService userDetailsService,
                          TwoFactorAuthenticationSuccessHandler twoFactorSuccessHandler,
                          com.heapdump.analyzer.service.EndedSessionRegistry endedSessions,
                          @org.springframework.beans.factory.annotation.Value("${" + SessionCookieConfig.PROPERTY + ":false}") boolean secureCookie) {
        this.userDetailsService = userDetailsService;
        this.twoFactorSuccessHandler = twoFactorSuccessHandler;
        this.endedSessions = endedSessions;
        this.secureCookie = secureCookie;
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    /**
     * 열기만 해도 상태가 바뀌는 GET — CSRF 토큰을 요구한다(보안 조치 S1-003). Spring MVC 는 GET 매핑으로 HEAD 도 처리하므로 HEAD 도 넣는다.
     * 경로를 바꾸거나 새로 만들면 여기와 화면 호출부(EventSource 는 {@code Common.withCsrfParam}) 를 함께 고칠 것.
     */
    static final String[] STATE_CHANGING_GET_PATHS = {
            "/analyze/progress/*",                // 힙 덤프 분석 시작(SSE) — 진행 화면 진입 = 분석 시작
            "/core-dump/analyze-progress/*",      // 코어 덤프 gdb 분석 시작(SSE)
            "/api/servers/*/transfer/stream",     // 원격 서버에서 파일 전송 시작(SSE, scp)
            "/api/class-instances/*",             // MAT 단독 쿼리 + 결과 캐시 저장(SSE)
            "/api/classloader-classes/*",
            "/api/dominator-refs/*",              // …/status/{f} 폴링은 두 단계라 걸리지 않는다
    };

    static final RequestMatcher CSRF_REQUIRED = new OrRequestMatcher(
            CsrfFilter.DEFAULT_CSRF_MATCHER, stateChangingGetMatcher());

    private static RequestMatcher stateChangingGetMatcher() {
        List<RequestMatcher> ms = new ArrayList<>();
        for (String p : STATE_CHANGING_GET_PATHS) {
            ms.add(PathPatternRequestMatcher.pathPattern(HttpMethod.GET, p));
            ms.add(PathPatternRequestMatcher.pathPattern(HttpMethod.HEAD, p));
        }
        return new OrRequestMatcher(ms);
    }

    /**
     * ID/PW 인증 제공자 — 잠김·비활성 검사를 <b>비밀번호 확인 뒤</b>로 옮겼다(보안 조치 S2-005, 2026-12-13).
     *
     * <p>Spring 기본값은 비밀번호를 보기 전에 잠김·비활성을 검사한다(DefaultPreAuthenticationChecks). 그래서 아무 비밀번호나 넣어도
     * 잠긴 계정은 {@code error=locked}, 비활성 계정은 {@code error=disabled} 로 갈려, 비밀번호 없이 계정의 존재와 상태가 드러났다.
     * 이제 틀린 비밀번호는 계정 상태와 무관하게 같은 {@code error=true} 이고, 맞았을 때만 잠김·비활성을 알린다.
     * ⚠ 사용자 결정: 잠긴 계정에 비밀번호를 계속 넣으면 맞는 순간 '잠김' 이 떠서 맞혔는지 알 수 있다 — 잠금이 대입 자체를
     * 막지는 못한다(잠긴 동안 로그인은 막는다). 검사 순서·제외 목록은 {@link AccountStatusUserDetailsChecker} 와 같다.
     */
    @Bean
    public DaoAuthenticationProvider daoAuthenticationProvider() {
        DaoAuthenticationProvider p = new DaoAuthenticationProvider(userDetailsService);
        p.setPasswordEncoder(passwordEncoder());
        p.setPreAuthenticationChecks(user -> { });
        p.setPostAuthenticationChecks(new AccountStatusUserDetailsChecker());
        return p;
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        http
            // ID/PW 인증은 위 daoAuthenticationProvider 빈 하나가 맡는다 — 빈이면 전역 AuthenticationManager 가 그것만 쓴다.
            // 여기서 .authenticationProvider()/.userDetailsService() 로 또 등록하면 실패 때 지역·전역 두 번 검사하고(bcrypt 2회),
            // 전역 쪽이 UserDetailsService 로 만든 기본 제공자면 잠김 검사가 다시 비밀번호 앞에 온다(S2-005 무력화)
            .authorizeHttpRequests(auth -> auth
                /*
                 * ERROR 디스패치(Tomcat → /error)는 세션 필터를 타지 않아(spring.session.servlet.filter-dispatcher-types)
                 * 항상 익명이다. 허용하지 않으면 DB 장애로 죽은 요청의 오류 페이지가 로그인 리다이렉트/401 로 바뀌어
                 * "세션 만료" 로 오인된다(docs/DB_OUTAGE_DISPLAY_PLAN.md ②). DbAwareErrorController 가 503 을 낸다.
                 */
                .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                .requestMatchers("/error").permitAll()
                // /fonts/** — 번들 글꼴. 인증 판정이 요청마다 JDBC 세션을 읽어 글꼴 도착이 늦어지고 로그인 화면에선 302 로 실패했다(함정 96)
                .requestMatchers("/login", "/css/**", "/js/**", "/fonts/**", "/favicon.ico", "/favicon.svg").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/account-requests").permitAll()
                // SSO 연동 진입점 (mode=sso 아닐 때는 컨트롤러가 /login redirect)
                .requestMatchers("/sso/login", "/sso/callback").permitAll()
                // OTP 2차인증 페이지 — ROLE_PRE_AUTH 부분 인증 토큰도 접근 가능해야 함
                .requestMatchers("/login/otp", "/login/otp/setup").authenticated()
                // 비밀번호 만료 강제 변경 페이지 — ROLE_PWD_EXPIRED 부분 인증 토큰도 접근 가능해야 함
                .requestMatchers("/login/password").authenticated()
                .requestMatchers("/admin/**", "/api/admin/**").hasRole("ADMIN")

                // ── Settings 변경 API: ADMIN 전용 (USER 는 GET 으로 조회만 가능) ──
                // 일반 General 설정 (compress / unreachable / DB 설정 / session timeout / dashboard days)
                .requestMatchers(HttpMethod.POST, "/api/settings/**").hasRole("ADMIN")
                // LLM 설정 mutation (분석/채팅/인사이트 액션과 분리)
                .requestMatchers(HttpMethod.POST,
                    "/api/llm/enabled",
                    "/api/llm/config",
                    "/api/llm/apikey",
                    "/api/llm/test-connection",
                    "/api/llm/chat-prompt",
                    "/api/llm/chat-restore-mode",
                    "/api/llm/file-attach",
                    "/api/llm/ratelimit"
                ).hasRole("ADMIN")
                // RAG 설정 mutation 은 위 /api/settings/** 패턴에 이미 포함됨
                // 서버 스캔 주기 / SSH local user / scp 임시 디렉터리 변경 (Servers Settings 영역)
                // scp-temp-dir 은 같은 묶음인데 빠져 있어 USER 가 바꿀 수 있었다(보안 조치 S1-002, 2026-12-12)
                .requestMatchers(HttpMethod.POST,
                    "/api/servers/scan-interval",
                    "/api/servers/ssh-local-user",
                    "/api/servers/scp-temp-dir"
                ).hasRole("ADMIN")
                // MAT -Xmx/-Xms 변경 — MemoryAnalyzer.ini 를 고쳐 모든 분석에 영향을 준다(S1-002). GET(조회)은 USER 허용
                .requestMatchers(HttpMethod.POST, "/api/mat/heap").hasRole("ADMIN")
                // 전체 분석 결과 삭제(Settings 'Clear All Results') — 모든 힙 덤프의 MAT 산출물·DB 상세를 지운다.
                // 화면은 USER 에게 버튼을 잠갔지만 서버 규칙이 없어 USER 가 직접 호출할 수 있었다(보안 조치 S2-001, 2026-12-13)
                .requestMatchers(HttpMethod.POST, "/api/results/clear", "/api/cache/clear").hasRole("ADMIN")
                // RAG 코퍼스 내보내기·지식 문서 본문 — 사내 코퍼스가 통째로 나가는 GET 이다(S1-002).
                // POST 만 묶는 /api/settings/** 규칙에 걸리지 않아 USER 에게 열려 있었다. 메서드를 정하지 않아 HEAD 도 막는다.
                // 목록(…/docs)은 본문이 없어 읽기 전용 화면용으로 USER 에게 둔다.
                .requestMatchers(
                    "/api/settings/rag/learning/export",
                    "/api/settings/rag/knowledge/export",
                    "/api/settings/rag/knowledge/docs/*"
                ).hasRole("ADMIN")

                // 본인 자기서비스 — 완전 인증된 모든 사용자 (PRE_AUTH 부분 인증 차단)
                // (/account/** — /account/memo 새창 페이지 포함)
                .requestMatchers("/account", "/account/**", "/api/account/**").hasAnyRole("ADMIN", "USER")

                // authenticated() 대신 hasAnyRole — OTP 대기(ROLE_PRE_AUTH) 상태의
                // 다른 경로 접근을 구조적으로 차단 (모든 계정 role 은 ADMIN|USER 뿐이라 의미 동일)
                .anyRequest().hasAnyRole("ADMIN", "USER")
            )
            .formLogin(form -> form
                .loginPage("/login")
                // 2FA 미사용/SSO 모드: "/" 즉시 redirect (기존 defaultSuccessUrl 시맨틱)
                // OTP 모드: ROLE_PRE_AUTH 토큰 교체 후 /login/otp(/setup) redirect
                .successHandler(twoFactorSuccessHandler)
                .failureHandler((req, res, ex) -> {
                    String url;
                    if (ex instanceof DisabledException) {
                        url = "/login?error=disabled";
                    } else if (ex instanceof LockedException) {
                        url = "/login?error=locked";
                    } else if (ex instanceof InternalAuthenticationServiceException) {
                        // 사용자 조회 자체가 실패(DB 연결 불가 등) — 자격 증명 오류로 보이면 안 된다
                        url = "/login?error=unavailable";
                    } else {
                        url = "/login?error=true";
                    }
                    res.sendRedirect(url);
                })
                .permitAll()
            )
            // PRE_AUTH(OTP 대기) 상태로 다른 경로 접근 시 403 대신 OTP 페이지로 유도
            .exceptionHandling(eh -> eh
                /*
                 * /api/** 는 302 → /login 대신 401 JSON.
                 * 기본 EntryPoint(formLogin) 는 리다이렉트를 보내는데, 브라우저 fetch 는 이를 자동 추종해
                 * 로그인 페이지 HTML 을 200 으로 받는다 → Common.fetchJSON 이 r.ok=true 로 보고 **성공 처리**.
                 * 세션 만료/로그아웃 후 저장이 "성공"으로 표시되고 데이터는 유실되는 조용한 실패였다.
                 * (익명 사용자의 CSRF 실패도 ExceptionTranslationFilter 가 AccessDeniedHandler 가 아니라
                 *  이 EntryPoint 로 보내므로 세션 만료 감지는 여기가 단일 지점이다.)
                 */
                .defaultAuthenticationEntryPointFor(
                    (req, res, ex) -> {
                        // 관리자 조치·본인 변경으로 끊긴 세션이면 이유를 알린다. code 는 그대로 SESSION_EXPIRED 라
                        // 기존 클라이언트 분기는 바뀌지 않고, ended·error 만 달라진다(session-timeout.js 가 ended 로 이동)
                        String ended = endedSessions.codeOf(req.getRequestedSessionId());
                        if (ended != null) {
                            writeApiError(res, HttpServletResponse.SC_UNAUTHORIZED, "SESSION_EXPIRED",
                                    com.heapdump.analyzer.service.EndedSessionRegistry.messageOf(ended), ended);
                        } else {
                            writeApiError(res, HttpServletResponse.SC_UNAUTHORIZED,
                                    "SESSION_EXPIRED", "로그인 세션이 만료되었습니다. 다시 로그인해 주세요.");
                        }
                    },
                    req -> req.getRequestURI().startsWith("/api/"))
                /*
                 * ⚠ 위 매핑만 등록하면 ExceptionHandlingConfigurer 가 "매핑이 하나뿐"이라는 이유로
                 * 그것을 **모든 요청의 기본 EntryPoint** 로 써버려, 페이지 라우트(/account 등)까지
                 * 로그인 리다이렉트 대신 401 JSON 을 받는다. 비-API 경로용 매핑을 명시적으로 함께 등록한다.
                 */
                .defaultAuthenticationEntryPointFor(
                    endedAwareLoginEntryPoint(),
                    req -> !req.getRequestURI().startsWith("/api/"))
                .accessDeniedHandler((req, res, ex) -> onAccessDenied(req, res, ex, endedSessions, secureCookie)))
            .logout(logout -> logout
                .logoutUrl("/logout")
                .logoutSuccessUrl("/login?logout=true")
                .permitAll()
            )
            .headers(headers -> headers
                .frameOptions(frame -> frame.sameOrigin())
            )
            /*
             * CSRF — 모든 경로의 상태 변경 메서드(POST·PUT·DELETE·PATCH)를 보호한다 (보안 조치 S1-004·S1-008, 2026-12-12).
             *
             * 종전엔 ADMIN 변경 API 와 /api/account/** 를 뺀 나머지 /api/** 를 면제했다. 면제 판정은 getRequestURI()(디코딩 전 원문)
             * 접두사 비교였고 인가는 디코딩한 경로로 비교해, /api/%73ettings/… 처럼 인코딩하면 인가는 ADMIN 규칙에 걸리면서 CSRF 는
             * 면제로 빠졌다(S1-008). 면제 자체를 없애 경로 표기와 무관하게 만들었다. 화면 쪽은 common.js 가 같은 출처로 가는 모든
             * fetch·XHR 에 토큰 헤더를 붙인다(FRONTEND.md 함정 102).
             *
             * 열기만 해도 작업이 시작되는 GET(분석 시작 SSE·원격 전송·MAT 단독 쿼리)도 토큰을 요구한다(S1-003). SameSite=Lax 쿠키는
             * 다른 사이트의 최상위 이동(링크)에 실리므로 GET 이라도 막아야 한다. EventSource 는 헤더를 못 붙여 _csrf 쿼리로 보낸다.
             */
            .csrf(csrf -> csrf
                .requireCsrfProtectionMatcher(CSRF_REQUIRED)
                // ERROR 디스패치는 원래 요청의 메서드(POST 포함)를 물려받는데 세션(=토큰 저장소)이 없다 —
                // 면제하지 않으면 오류 페이지 렌더가 CSRF 거부(403)로 바뀐다
                .ignoringRequestMatchers(new DispatcherTypeRequestMatcher(DispatcherType.ERROR))
            )
            // 인증 전 multipart 파싱 차단(S1-010) — CsrfFilter 의 getParameter("_csrf") 가 본문을 파싱하기 전에 거른다
            .addFilterBefore(new MultipartGuardFilter(), CsrfFilter.class);

        return http.build();
    }

    /**
     * /api/** 의 인증/인가 실패 응답 — 리다이렉트 대신 JSON.
     * code 는 클라이언트 분기용(SESSION_EXPIRED 면 재로그인 유도), error 는 그대로 노출 가능한 한국어 메시지.
     * 값에 따옴표/역슬래시가 없는 상수만 전달하므로 별도 escape 없이 조립한다.
     */
    /** 화면 요청의 CSRF 실패를 보내는 곳 — 로그인 화면이 {@code error=expired} 로 "세션이 만료됐습니다" 를 띄운다(함정 99). */
    static final String CSRF_EXPIRED_REDIRECT = "/login?error=expired";

    /**
     * 인가 거부 처리 — CsrfFilter 의 CSRF 실패도 여기로 온다(익명 포함). 순서가 의미를 가진다:
     * ① {@code /api/**} → JSON ② 세션이 살아 있는 OTP·비밀번호 만료 단계 → 그 화면(새 토큰을 받는다)
     * ③ <b>화면 요청의 CSRF 실패 → 로그인 화면 + 로그</b> ④ 그 외 403.
     *
     * <p>③ 은 2026-12-10 에 생겼다. 로그인 화면을 세션 유효 시간(3h)보다 오래 열어 두고 제출하면 세션에 있던 토큰이 사라져
     * {@code POST /login} 이 CSRF 로 거부되는데, 종전엔 ④ 의 {@code sendError(403)} 로 끝나 오류 템플릿이 없는 Boot 기본
     * Whitelabel 화면이 나왔고 애플리케이션 로그에도 남지 않았다(접근 로그에만 403).
     */
    static void onAccessDenied(HttpServletRequest req, HttpServletResponse res, AccessDeniedException ex) throws IOException {
        onAccessDenied(req, res, ex, null);
    }

    /**
     * {@code ended} — 계정 변경으로 끊긴 세션의 이유(S2-002 후속). 지워진 세션 쿠키로 온 변경 요청은 토큰도 함께 사라져
     * 미인증 진입점이 아니라 여기(CSRF 실패)로 오므로, 여기서도 일반 만료 대신 이유를 알린다.
     */
    static void onAccessDenied(HttpServletRequest req, HttpServletResponse res, AccessDeniedException ex,
                               com.heapdump.analyzer.service.EndedSessionRegistry ended) throws IOException {
        onAccessDenied(req, res, ex, ended, false);
    }

    /**
     * {@code secureCookie} — 세션 쿠키에 항상 Secure 를 붙이는 구성(S2-006). 이때 http 로 온 요청의 CSRF 실패는 거의 다
     * '브라우저가 Secure 쿠키를 버려 세션이 없다' 는 뜻이라, 일반 만료 로그 옆에 원인을 WARN 으로 남긴다 — 화면에는 만료 문구만
     * 되풀이되고 오류 로그가 없어 원인을 찾기 어렵기 때문이다(함정 105).
     */
    static void onAccessDenied(HttpServletRequest req, HttpServletResponse res, AccessDeniedException ex,
                               com.heapdump.analyzer.service.EndedSessionRegistry ended, boolean secureCookie) throws IOException {
        boolean csrf = ex instanceof MissingCsrfTokenException || ex instanceof InvalidCsrfTokenException;
        String endedCode = (csrf && ended != null) ? ended.codeOf(req.getRequestedSessionId()) : null;
        // 인증은 됐지만 거부된 API 요청도 HTML 이 아닌 JSON 으로 (호출자가 분기 가능하도록)
        if (req.getRequestURI().startsWith("/api/")) {
            if (endedCode != null) {
                writeApiError(res, HttpServletResponse.SC_UNAUTHORIZED, "SESSION_EXPIRED",
                        com.heapdump.analyzer.service.EndedSessionRegistry.messageOf(endedCode), endedCode);
            } else if (csrf) {
                // CSRF 토큰 소실/불일치 = 세션이 교체됐다는 신호 → 재로그인 유도
                writeApiError(res, HttpServletResponse.SC_UNAUTHORIZED,
                        "SESSION_EXPIRED", "로그인 세션이 만료되었습니다. 다시 로그인해 주세요.");
            } else {
                writeApiError(res, HttpServletResponse.SC_FORBIDDEN,
                        "FORBIDDEN", "이 작업을 수행할 권한이 없습니다.");
            }
            return;
        }
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a != null) {
            boolean preAuth = a.getAuthorities().stream()
                    .anyMatch(g -> TwoFactorAuthenticationSuccessHandler.ROLE_PRE_AUTH.equals(g.getAuthority()));
            if (preAuth) {
                res.sendRedirect("/login/otp");
                return;
            }
            // 비밀번호 만료(ROLE_PWD_EXPIRED) 부분 인증 → 강제 변경 페이지로 유도
            boolean pwdExpired = a.getAuthorities().stream()
                    .anyMatch(g -> PasswordPolicyConfigService.ROLE_PWD_EXPIRED.equals(g.getAuthority()));
            if (pwdExpired) {
                res.sendRedirect("/login/password");
                return;
            }
        }
        if (endedCode != null) {
            res.sendRedirect(req.getContextPath() + "/login?ended=" + endedCode);
            return;
        }
        if (csrf) {
            logger.info("[Security] action=csrf-denied path={} method={} reason={} session={} ip={} -> {}",
                    req.getRequestURI(), req.getMethod(), ex.getClass().getSimpleName(), sessionState(req),
                    LoginHistoryRecorder.extractIp(req), CSRF_EXPIRED_REDIRECT);
            if (secureCookie && !com.heapdump.analyzer.util.ClientIp.isHttps(req)) {
                logger.warn("[Security] action=csrf-denied hint=secure-cookie-over-http path={} ip={} — {}=true 인데 이 요청은 http 로 왔다."
                        + " 브라우저는 http 로 받은 Secure 쿠키를 저장하지 않으므로 이 접속으로는 로그인할 수 없다."
                        + " https 로 접속하거나 설정을 끈다(앞단 https 프록시라면 Client IP (Proxy) 에 프록시 등록이 빠져 http 로 보이는 것일 수 있다)",
                        req.getRequestURI(), LoginHistoryRecorder.extractIp(req), SessionCookieConfig.PROPERTY);
            }
            res.sendRedirect(CSRF_EXPIRED_REDIRECT);
            return;
        }
        res.sendError(HttpServletResponse.SC_FORBIDDEN); // 기존 기본 403 동작 보존
    }

    /**
     * 화면 경로의 미인증 진입점 — 끊긴 이유가 있으면 {@code /login?ended=코드}, 없으면 종전대로 {@code /login}.
     * 코드는 {@code EndedSessionRegistry} 의 고정 값이라 주소에 그대로 붙여도 된다(문구는 로그인 화면이 코드로 고른다).
     */
    private org.springframework.security.web.AuthenticationEntryPoint endedAwareLoginEntryPoint() {
        org.springframework.security.web.AuthenticationEntryPoint login =
                new org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint("/login");
        return (req, res, ex) -> {
            String ended = endedSessions.codeOf(req.getRequestedSessionId());
            if (ended != null) {
                res.sendRedirect(req.getContextPath() + "/login?ended=" + ended);
                return;
            }
            login.commence(req, res, ex);
        };
    }

    /** 로그용 — 쿠키로 온 세션이 없으면 none, 있는데 저장소에 없으면(만료·정리됨) expired. */
    static String sessionState(HttpServletRequest req) {
        if (req.getRequestedSessionId() == null) return "none";
        return req.isRequestedSessionIdValid() ? "valid" : "expired";
    }

    static void writeApiError(HttpServletResponse res, int status, String code, String message) {
        writeApiError(res, status, code, message, null);
    }

    /** {@code ended} — 계정 변경으로 끊긴 세션의 이유 코드(고정 값). 있으면 본문에 함께 싣는다. 값은 모두 상수라 이스케이프하지 않는다. */
    static void writeApiError(HttpServletResponse res, int status, String code, String message, String ended) {
        try {
            res.setStatus(status);
            res.setContentType("application/json;charset=UTF-8");
            res.setCharacterEncoding("UTF-8");
            res.getWriter().write("{\"success\":false,\"code\":\"" + code + "\""
                    + (ended != null ? ",\"ended\":\"" + ended + "\"" : "")
                    + ",\"error\":\"" + message + "\"}");
        } catch (java.io.IOException e) {
            // 응답이 이미 커밋된 경우 — 더 할 수 있는 일이 없다
            logger.debug("[Security] API 오류 응답 쓰기 실패 (status={}, code={}): {}", status, code, e.toString());
        }
    }
}
