package com.heapdump.analyzer.logging;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.encoder.PatternLayoutEncoder;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.OutputStreamAppender;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ApplicationListener;
import org.springframework.core.io.support.SpringFactoriesLoader;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 로그 줄 위조 차단 (보안 조치 S6-002, BACKEND_NOTES.md 함정 134). */
class LineSafeEncoderTest {

    /** 운영 application.properties 의 패턴 — 예외 변환자가 없어 Logback 이 스스로 붙인다. */
    private static final String OURS = "%d{HH:mm:ss} [%thread] %-5level %logger{36} - %msg%n";
    private static final String FAKE = "2026-12-23 16:00:00.000 [exec-1] INFO  c.h.a.c.AdminController - [User] action=delete target=x by=admin";

    private static String render(String pattern, Consumer<Logger> use) {
        LoggerContext ctx = new LoggerContext();
        ctx.setMDCAdapter(new ch.qos.logback.classic.util.LogbackMDCAdapter());
        PatternLayoutEncoder enc = new PatternLayoutEncoder();
        enc.setContext(ctx);
        enc.setPattern(pattern);
        enc.setCharset(StandardCharsets.UTF_8);
        enc.start();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        OutputStreamAppender<ILoggingEvent> app = new OutputStreamAppender<>();
        app.setContext(ctx);
        app.setEncoder(enc);
        app.setOutputStream(out);
        app.start();
        Logger root = ctx.getLogger("ROOT");
        root.addAppender(app);
        assertEquals(1, LineSafeLoggingListener.install(ctx));
        assertEquals(0, LineSafeLoggingListener.install(ctx), "두 번 감싸지 않는다");
        use.accept(ctx.getLogger("t"));
        ctx.getStatusManager().getCopyOfStatusList().stream().filter(st -> st.getThrowable() != null)
                .findFirst().ifPresent(st -> { throw new AssertionError("인코더 오류", st.getThrowable()); });
        ctx.stop();
        return out.toString(StandardCharsets.UTF_8);
    }

    private static void assertNoForgedLine(String log) {
        assertTrue(log.contains("action=delete"), log);
        log.lines().forEach(l -> assertFalse(l.startsWith("2026-12-23 16:00"), "가짜 줄이 독립된 줄로 찍혔다:\n" + log));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\n", "\r\n", "\r", "\u0085", "\u2028", "\u2029"})
    @DisplayName("메시지·인자의 줄바꿈은 줄을 바꾸지 못한다")
    void messageStaysOnOneLine(String nl) {
        String log = render(OURS, l -> l.warn("name='{}'", "a" + nl + FAKE));
        assertNoForgedLine(log);
        assertEquals(1, log.split("[\n\r\u0085\u2028\u2029]").length, log);
    }

    @ParameterizedTest
    @ValueSource(strings = {OURS, "%m%n%wEx", "%msg%n%ex{full}", "%msg%n%xEx", "%msg%n%rEx"})
    @DisplayName("예외·원인·억제된 예외의 문구도 마찬가지 — 스택 줄은 그대로 남는다")
    void throwableMessages(String pattern) {
        IllegalStateException e = new IllegalStateException("바깥\n" + FAKE, new IllegalArgumentException("안쪽\n" + FAKE));
        e.addSuppressed(new RuntimeException("억제\n" + FAKE));
        String log = render(pattern, l -> l.error("실패", e));
        assertNoForgedLine(log);
        assertTrue(log.contains("바깥\\n") && log.contains("안쪽\\n") && log.contains("억제\\n"), log);
        assertTrue(log.lines().filter(s -> s.trim().startsWith("at ")).count() > 5, "스택 추적이 사라졌다:\n" + log);
    }

    @Test
    @DisplayName("순환 원인도 끝난다")
    void cyclicCause() {
        Exception a = new Exception("a"), b = new Exception("b", a);
        a.initCause(b);
        assertTrue(render(OURS, l -> l.error("x", a)).contains("CIRCULAR"));
    }

    @Test
    @DisplayName("터미널 제어문자는 _ 로, 탭·한글은 그대로, 바꿀 것이 없으면 같은 객체")
    void otherCharacters() {
        assertEquals("_[31m한글\t끝", LineSafeEncoder.oneLine("\u001b[31m한글\t끝"));
        String plain = "평범한 로그 action=x by=admin";
        assertSame(plain, LineSafeEncoder.oneLine(plain));
    }

    @Test
    @DisplayName("Boot 가 기동할 때 읽도록 spring.factories 에 등록돼 있고, 로그 설정 바로 뒤에 돈다")
    void registered() {
        var listeners = SpringFactoriesLoader.forDefaultResourceLocation().load(ApplicationListener.class);
        assertTrue(listeners.stream().anyMatch(LineSafeLoggingListener.class::isInstance));
        assertTrue(new LineSafeLoggingListener().getOrder()
                > org.springframework.boot.context.logging.LoggingApplicationListener.DEFAULT_ORDER);
    }
}
