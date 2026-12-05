package com.heapdump.analyzer.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.web.WebProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.concurrent.TimeUnit;

/**
 * 번들 글꼴({@code /fonts/**})에 1년 + {@code immutable} 캐시를 준다.
 *
 * <p><b>왜 필요한가 (2026-12-05 새로고침·이동 시 글꼴 흔들림):</b>
 * 캐시 헤더를 정하는 설정이 없어 Spring Security 의 기본 헤더
 * ({@code CacheControlHeadersWriter})가 정적 파일에까지
 * {@code no-cache, no-store} 를 붙였다. 그래서 페이지를 열 때마다
 * {@code JetBrainsMono-*.woff2}·{@code D2Coding-*.woff2}(각 1.5MB)를 다시 받았고,
 * {@code @font-face} 가 {@code font-display: swap} 이라 받는 동안 대체 글꼴로 그렸다가
 * 도착하면 바꿔 그려 고정폭 글자(숫자·표·파일명)가 매번 움찔했다.
 *
 * <p>Security 의 헤더 writer 는 응답에 Cache-Control 이 이미 있으면 덮어쓰지 않으므로
 * 여기서 정한 값이 그대로 나간다. CSS/JS 등 나머지 정적 파일은 {@link #staticNoCacheDefault()} 가
 * <b>재검증(no-cache → 304)</b> 을 기본값으로 건다 — 링크의 {@code ?v=} 키가 실제 변경과 맞춰 관리되지 않아
 * 긴 캐시를 주면 배포 후 옛 화면이 남는다. ⚠ 이 기본값을 {@code application.properties} 에 두지 말 것 —
 * 그 파일은 {@code .gitignore} 대상이라 저장소·k8s 패키지에 실리지 않아, 다른 환경에서는 조용히 no-store 로 돌아간다.
 *
 * <p>⚠ <b>글꼴 파일 내용을 바꿀 때는 파일명을 바꿀 것</b>(같은 이름으로 덮어쓰면 1년 동안 옛 파일이 쓰인다).
 * 함정 96(docs/guide/FRONTEND.md).
 */
@Configuration
public class StaticResourceCacheConfig implements WebMvcConfigurer {

    private static final Logger logger = LoggerFactory.getLogger(StaticResourceCacheConfig.class);

    static final String FONT_PATTERN = "/fonts/**";
    static final CacheControl FONT_CACHE = CacheControl.maxAge(365, TimeUnit.DAYS).cachePublic().immutable();

    /**
     * {@code spring.web.resources.cache.cachecontrol.*} 를 아무것도 지정하지 않았을 때만 {@code no-cache} 를 넣는다.
     * properties 로 직접 정한 값이 있으면 그대로 둔다. static — 설정 클래스를 이르게 만들지 않기 위해.
     */
    @Bean
    static BeanPostProcessor staticNoCacheDefault() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (bean instanceof WebProperties wp) applyNoCacheDefault(wp);
                return bean;
            }
        };
    }

    /** @return 기본값을 넣었으면 true */
    static boolean applyNoCacheDefault(WebProperties wp) {
        WebProperties.Resources.Cache.Cachecontrol cc = wp.getResources().getCache().getCachecontrol();
        boolean unset = cc.getMaxAge() == null && cc.getNoCache() == null && cc.getNoStore() == null
                && cc.getCachePublic() == null && cc.getCachePrivate() == null && cc.getMustRevalidate() == null
                && cc.getSMaxAge() == null;
        if (unset) {
            cc.setNoCache(true);
            logger.info("[Cache] 정적 리소스(CSS/JS 등) 기본 Cache-Control: no-cache (재검증, 변경 없으면 304)");
        } else {
            logger.info("[Cache] spring.web.resources.cache.cachecontrol.* 이 지정돼 있어 그 값을 쓴다");
        }
        return unset;
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler(FONT_PATTERN)
                .addResourceLocations("classpath:/static/fonts/")
                .setCacheControl(FONT_CACHE);
        logger.info("[Cache] 번들 글꼴 {} → Cache-Control: {} (CSS/JS 는 no-cache 재검증)",
                FONT_PATTERN, FONT_CACHE.getHeaderValue());
    }
}
