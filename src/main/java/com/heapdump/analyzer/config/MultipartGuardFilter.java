package com.heapdump.analyzer.config;

import com.heapdump.analyzer.util.ClientIp;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Locale;

/**
 * 인증 전 multipart 본문 파싱 차단 (보안 조치 S1-010, 2026-12-12).
 *
 * <p>{@code CsrfFilter} 는 토큰이 헤더에 없으면 {@code request.getParameter("_csrf")} 를 부른다. multipart 요청이면 이 한 번의
 * 호출로 Tomcat 이 본문 전체를 {@code spring.servlet.multipart.max-request-size}(운영 20GB)까지 디스크에 파싱한다. 이 일은
 * 인가 판정보다 앞이라 <b>익명 사용자</b>가 {@code POST /login} 같은 아무 경로로 큰 본문을 보내 디스크를 채울 수 있었다.
 *
 * <p>이 필터는 {@code CsrfFilter} 바로 앞에서(세션의 인증 정보는 이미 읽을 수 있다) multipart 요청을 본문을 읽지 않고 거절한다.
 * <ol>
 *   <li>업로드 엔드포인트가 아닌 경로 → 415. 업로드가 아닌 화면·API 는 multipart 를 받지 않는다.</li>
 *   <li>완전 인증(ROLE_ADMIN·ROLE_USER)이 아닌 사용자 → 401(API) / 로그인 화면(그 외). OTP 대기·비밀번호 만료 단계도 막는다.</li>
 * </ol>
 * 거절 응답에는 {@code Connection: close} 를 붙여 Tomcat 이 남은 본문을 읽느라 붙잡히지 않게 한다.
 *
 * <p>⚠ 새 업로드 엔드포인트(@RequestParam MultipartFile)를 만들면 {@link #UPLOAD_ENDPOINTS} 에도 넣어야 한다 — 빠뜨리면 415 가 난다.
 * {@code MultipartGuardFilterTest} 가 컨트롤러의 MultipartFile 핸들러와 이 목록을 대조한다.
 */
public class MultipartGuardFilter extends OncePerRequestFilter {

    private static final Logger logger = LoggerFactory.getLogger(MultipartGuardFilter.class);

    /** multipart 를 받는 엔드포인트 — 컨트롤러의 MultipartFile 핸들러와 1:1. */
    static final String[] UPLOAD_PATHS = {
            "/upload",
            "/api/upload",
            "/api/core-dump/upload",
            "/api/core-dump/*/exec",
            "/api/core-dump/*/libs",
            "/api/gc-log/upload",
            "/api/thread-dump/upload",
            "/api/sosreport/upload",
            "/api/settings/rag/learning/import",
            "/api/settings/rag/knowledge/import",
    };

    static final RequestMatcher UPLOAD_ENDPOINTS = uploadMatcher();

    private static RequestMatcher uploadMatcher() {
        RequestMatcher[] ms = new RequestMatcher[UPLOAD_PATHS.length];
        for (int i = 0; i < UPLOAD_PATHS.length; i++) {
            ms[i] = PathPatternRequestMatcher.pathPattern(HttpMethod.POST, UPLOAD_PATHS[i]);
        }
        return new OrRequestMatcher(ms);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        if (!isMultipart(req)) {
            chain.doFilter(req, res);
            return;
        }
        if (!UPLOAD_ENDPOINTS.matches(req)) {
            reject(req, res, "not-upload-endpoint", HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE,
                    "MULTIPART_NOT_ALLOWED", "이 경로는 파일 업로드를 받지 않습니다.");
            return;
        }
        if (!fullyAuthenticated(SecurityContextHolder.getContext().getAuthentication())) {
            reject(req, res, "unauthenticated", HttpServletResponse.SC_UNAUTHORIZED,
                    "SESSION_EXPIRED", "로그인 세션이 만료되었습니다. 다시 로그인해 주세요.");
            return;
        }
        chain.doFilter(req, res);
    }

    static boolean isMultipart(HttpServletRequest req) {
        String ct = req.getContentType();
        return ct != null && ct.toLowerCase(Locale.ROOT).startsWith("multipart/");
    }

    /** 완전 인증 — 익명·OTP 대기(ROLE_PRE_AUTH)·비밀번호 만료(ROLE_PWD_EXPIRED) 부분 인증은 아니다. */
    static boolean fullyAuthenticated(Authentication a) {
        if (a == null || !a.isAuthenticated() || a instanceof AnonymousAuthenticationToken) return false;
        for (GrantedAuthority g : a.getAuthorities()) {
            String r = g.getAuthority();
            if ("ROLE_ADMIN".equals(r) || "ROLE_USER".equals(r)) return true;
        }
        return false;
    }

    private static void reject(HttpServletRequest req, HttpServletResponse res, String reason, int status,
                               String code, String message) throws IOException {
        long declared = req.getContentLengthLong();
        logger.warn("[Security] action=multipart-rejected path={} method={} reason={} contentLength={} ip={}",
                req.getRequestURI(), req.getMethod(), reason, declared, ClientIp.resolve(req));
        res.setHeader("Connection", "close");
        if (req.getRequestURI().startsWith("/api/") || status != HttpServletResponse.SC_UNAUTHORIZED) {
            SecurityConfig.writeApiError(res, status, code, message);
        } else {
            // 화면 경로(/upload)의 미인증은 다른 화면 요청처럼 로그인으로 보낸다
            res.sendRedirect("/login");
        }
    }
}
