package com.heapdump.analyzer.config;

import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.Part;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.multipart.MultipartFile;

import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 인증 전 multipart 파싱 차단 (보안 조치 S1-010).
 * ① 거절할 때 본문·파라미터에 손대지 않는다 ② 업로드 엔드포인트 목록이 컨트롤러와 어긋나지 않는다.
 */
class MultipartGuardFilterTest {

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    /** 본문을 읽거나 파라미터를 파싱하면 바로 실패하는 요청 — Tomcat 이 디스크로 파싱하는 지점들. */
    static class UntouchableRequest extends MockHttpServletRequest {
        UntouchableRequest(String uri) {
            super("POST", uri);
            setContentType("multipart/form-data; boundary=XyZ");
            setContent(new byte[1024]);
        }
        @Override public String getParameter(String name) { fail("getParameter(" + name + ") — 본문 파싱"); return null; }
        @Override public Map<String, String[]> getParameterMap() { fail("getParameterMap — 본문 파싱"); return null; }
        @Override public ServletInputStream getInputStream() { fail("getInputStream — 본문 읽기"); return null; }
        @Override public Collection<Part> getParts() { fail("getParts — 본문 파싱"); return null; }
    }

    @Test
    @DisplayName("익명 업로드·비업로드 경로 거절 — 본문을 읽지 않고 Connection: close 로 끝낸다")
    void rejectsWithoutTouchingBody() throws Exception {
        for (String uri : List.of("/api/upload", "/login", "/api/settings/compress")) {
            MockHttpServletResponse res = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            new MultipartGuardFilter().doFilter(new UntouchableRequest(uri), res, chain);
            assertNull(chain.getRequest(), uri + " 는 다음 필터로 넘어가면 안 된다");
            assertEquals("close", res.getHeader("Connection"), uri);
            assertEquals(uri.equals("/api/upload") ? 401 : 415, res.getStatus(), uri);
        }
    }

    @Test
    @DisplayName("완전 인증 + 업로드 경로는 통과, multipart 가 아니면 언제나 통과")
    void passesAuthenticatedUploadAndNonMultipart() throws Exception {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "sectest-user", null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        MockFilterChain chain = new MockFilterChain();
        new MultipartGuardFilter().doFilter(new UntouchableRequest("/api/core-dump/core.123/libs"),
                new MockHttpServletResponse(), chain);
        assertNotNull(chain.getRequest());

        SecurityContextHolder.clearContext();
        MockHttpServletRequest json = new MockHttpServletRequest("POST", "/login");
        json.setContentType("application/x-www-form-urlencoded");
        MockFilterChain chain2 = new MockFilterChain();
        new MultipartGuardFilter().doFilter(json, new MockHttpServletResponse(), chain2);
        assertNotNull(chain2.getRequest(), "로그인 폼 같은 일반 요청은 이 필터와 무관");
    }

    @Test
    @DisplayName("업로드 엔드포인트 목록 = 컨트롤러의 MultipartFile 핸들러 (새 업로드 API 를 만들고 빠뜨리면 415)")
    void uploadPathsMatchControllers() throws Exception {
        ClassPathScanningCandidateComponentProvider scan = new ClassPathScanningCandidateComponentProvider(false);
        scan.addIncludeFilter(new AnnotationTypeFilter(Controller.class));
        Set<String> fromControllers = new TreeSet<>();
        for (BeanDefinition bd : scan.findCandidateComponents("com.heapdump.analyzer.controller")) {
            for (Method m : Class.forName(bd.getBeanClassName()).getDeclaredMethods()) {
                // 람다 본문(lambda$…)·내부 도우미(doImport 등)는 핸들러가 아니다 — 매핑 애너테이션이 있는 메서드만
                if (m.isSynthetic() || !takesMultipart(m) || !isHandler(m)) continue;
                PostMapping pm = m.getAnnotation(PostMapping.class);
                assertNotNull(pm, "MultipartFile 을 받는 핸들러는 POST 여야 한다: " + m);
                String[] paths = pm.value().length > 0 ? pm.value() : pm.path();
                for (String p : paths) fromControllers.add(p.replaceAll("\\{[^/]+}", "*"));
            }
        }
        assertEquals(fromControllers, new TreeSet<>(Arrays.asList(MultipartGuardFilter.UPLOAD_PATHS)));
    }

    private static boolean isHandler(Method m) {
        return Arrays.stream(m.getAnnotations()).anyMatch(a ->
                a.annotationType().isAnnotationPresent(org.springframework.web.bind.annotation.RequestMapping.class)
                        || a.annotationType() == org.springframework.web.bind.annotation.RequestMapping.class);
    }

    private static boolean takesMultipart(Method m) {
        for (Type t : m.getGenericParameterTypes()) {
            if (t == MultipartFile.class || t == MultipartFile[].class) return true;
            if (t instanceof ParameterizedType pt
                    && Arrays.stream(pt.getActualTypeArguments()).anyMatch(a -> a == MultipartFile.class)) return true;
        }
        return false;
    }
}
