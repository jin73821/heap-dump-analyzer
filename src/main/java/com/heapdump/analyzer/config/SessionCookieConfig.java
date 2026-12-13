package com.heapdump.analyzer.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.session.web.http.CookieSerializer;
import org.springframework.session.web.http.DefaultCookieSerializer;

/**
 * 세션 쿠키 직렬화기 — Secure 속성을 {@code application.properties} 의 {@code security.session.secure-cookie} 로 정한다
 * (2026-12-13, 보안 조치 S2-006).
 *
 * <p><b>기동할 때 한 번만 읽는다. 화면·API·settings.json 으로는 바꿀 수 없다</b> — 사용자 결정(12-13): 화면 스위치는
 * http 로 접속하는 환경에서 잘못 켜면 관리자까지 로그인할 수 없게 되어 위험 부담이 크다(AUTH_SECURITY.md 함정 105).
 * 런타임 설정 5곳 동기화(함정 40)에 넣지 말 것.
 *
 * <ul>
 *   <li>false(기본) — Secure 를 정하지 않는다: Spring Session 기본 동작대로 {@code request.isSecure()} 일 때만 붙인다(종전과 같음).</li>
 *   <li>true — 항상 Secure. 모든 사용자가 https 로 접속할 때만 켠다.</li>
 * </ul>
 *
 * <p>이 빈이 있으면 Boot 의 기본 직렬화기({@code SessionAutoConfiguration}, {@code @ConditionalOnMissingBean(CookieSerializer)})
 * 는 만들어지지 않는다. 그래서 {@code server.servlet.session.cookie.*} 속성은 읽히지 않는다 — 지금은 하나도 쓰지 않으며,
 * 쿠키 모양(이름 SESSION, Path=/, HttpOnly, SameSite=Lax)은 {@link DefaultCookieSerializer} 기본값 그대로다.
 */
@Configuration
public class SessionCookieConfig {

    private static final Logger logger = LoggerFactory.getLogger(SessionCookieConfig.class);

    /** properties 키 — {@code SecurityConfig} 의 CSRF 실패 안내도 같은 키를 읽는다. */
    public static final String PROPERTY = "security.session.secure-cookie";

    @Bean
    public CookieSerializer cookieSerializer(@Value("${" + PROPERTY + ":false}") boolean secureCookie) {
        if (secureCookie) {
            logger.info("[SessionCookie] secure-cookie=true — 세션 쿠키에 항상 Secure 를 붙인다. http 로 접속하면 로그인할 수 없다"
                    + " (끄기: application.properties {}=false 후 재빌드·재기동, 또는 환경변수 SECURITY_SESSION_SECURECOOKIE=false 후 재기동)", PROPERTY);
        } else {
            logger.info("[SessionCookie] secure-cookie=false — https 로 직접 받은 요청에만 Secure 를 붙인다(기본)");
        }
        return build(secureCookie);
    }

    /** false 면 Secure 를 정하지 않는다. ⚠ setUseSecureCookie(false) 와 다르다 — false 를 넣으면 https 에서도 Secure 가 빠진다. */
    static DefaultCookieSerializer build(boolean secureCookie) {
        DefaultCookieSerializer s = new DefaultCookieSerializer();
        if (secureCookie) s.setUseSecureCookie(true);
        return s;
    }
}
