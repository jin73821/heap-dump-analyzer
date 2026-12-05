package com.heapdump.analyzer.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 정적 리소스 캐시 정책 (2026-12-05 제보: 새로고침·페이지 이동 때마다 글꼴이 잠깐 흔들렸다 — 함정 96).
 *
 * <p>캐시 헤더 설정이 없으면 Spring Security 기본 헤더가 글꼴에까지 {@code no-store} 를 붙여 페이지마다
 * 1.5MB 글꼴을 다시 받고 {@code font-display: swap} 으로 바꿔 그린다. 오류 없이 화면으로만 드러나는
 * 부류라 세 고정점을 박아 둔다.
 */
class StaticResourceCacheConfigTest {

    private static String read(String path) throws IOException {
        return new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("글꼴은 1년 public immutable — 내용을 바꾸면 파일명을 바꾸는 규칙과 짝")
    void fontsAreImmutable() {
        assertEquals("/fonts/**", StaticResourceCacheConfig.FONT_PATTERN);
        String v = StaticResourceCacheConfig.FONT_CACHE.getHeaderValue();
        assertTrue(v.contains("max-age=31536000"), v);
        assertTrue(v.contains("public"), v);
        assertTrue(v.contains("immutable"), v);
        assertTrue(Files.isDirectory(Paths.get("src/main/resources/static/fonts")),
                "글꼴 위치(classpath:/static/fonts/)가 바뀌면 addResourceLocations 도 바꿀 것");
    }

    @Test
    @DisplayName("CSS/JS 는 코드 기본값으로 no-cache 재검증 — properties(.gitignore 대상)에 의존하지 않는다")
    void cssJsNoCacheDefaultInCode() {
        org.springframework.boot.autoconfigure.web.WebProperties wp = new org.springframework.boot.autoconfigure.web.WebProperties();
        assertTrue(StaticResourceCacheConfig.applyNoCacheDefault(wp), "아무것도 지정하지 않았는데 기본값을 넣지 않았다");
        assertEquals(Boolean.TRUE, wp.getResources().getCache().getCachecontrol().getNoCache());
        assertEquals("no-cache", wp.getResources().getCache().getCachecontrol().toHttpCacheControl().getHeaderValue());
    }

    @Test
    @DisplayName("properties 로 cachecontrol 을 직접 정했으면 코드 기본값이 덮지 않는다")
    void explicitPropertiesWin() {
        org.springframework.boot.autoconfigure.web.WebProperties wp = new org.springframework.boot.autoconfigure.web.WebProperties();
        wp.getResources().getCache().getCachecontrol().setMaxAge(java.time.Duration.ofMinutes(5));
        assertFalse(StaticResourceCacheConfig.applyNoCacheDefault(wp));
        assertEquals(null, wp.getResources().getCache().getCachecontrol().getNoCache());
    }

    @Test
    @DisplayName("이 서버의 properties 가 CSS/JS 에 긴 캐시를 주지 않는다 — ?v= 가 관리되지 않아 옛 화면이 남는다")
    void noLongCacheInLocalProperties() throws IOException {
        java.nio.file.Path p = Paths.get("src/main/resources/application.properties");
        if (!Files.exists(p)) return;   // .gitignore 대상 — 새 체크아웃에는 없다
        String props = read(p.toString());
        assertFalse(Pattern.compile("(?m)^spring\\.web\\.resources\\.cache\\.(period|cachecontrol\\.max-age)=").matcher(props).find(),
                "CSS/JS 에 긴 캐시를 주려면 ?v= 키 관리부터 바로잡을 것(함정 96)");
    }

    @Test
    @DisplayName("/fonts/** 는 permitAll — 인증 판정이 요청마다 JDBC 세션을 읽고 로그인 화면에선 302 로 실패한다")
    void fontsArePublic() throws IOException {
        String sec = read("src/main/java/com/heapdump/analyzer/config/SecurityConfig.java");
        Matcher m = Pattern.compile("\\.requestMatchers\\(([^)]*\"/css/\\*\\*\"[^)]*)\\)\\.permitAll\\(\\)").matcher(sec);
        assertTrue(m.find(), "정적 리소스 permitAll 줄을 찾지 못함");
        assertTrue(m.group(1).contains("\"/fonts/**\""), m.group(1));
    }
}
