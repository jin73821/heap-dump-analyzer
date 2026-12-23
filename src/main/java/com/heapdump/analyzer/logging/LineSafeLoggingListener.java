package com.heapdump.analyzer.logging;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Appender;
import ch.qos.logback.core.OutputStreamAppender;
import ch.qos.logback.core.encoder.Encoder;
import org.slf4j.ILoggerFactory;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.boot.context.logging.LoggingApplicationListener;
import org.springframework.context.ApplicationListener;
import org.springframework.core.Ordered;

import java.util.Iterator;

/**
 * Boot 가 로그 설정을 끝낸 직후 콘솔·파일 appender 의 인코더를 {@link LineSafeEncoder} 로 감싼다(보안 조치 S6-002).
 * 빈이 만들어지기 전이라 {@code META-INF/spring.factories} 로 등록한다. 패턴·회전·레벨 설정은 Boot 것을 그대로 쓴다.
 */
public class LineSafeLoggingListener implements ApplicationListener<ApplicationEnvironmentPreparedEvent>, Ordered {

    @Override
    public int getOrder() {
        return LoggingApplicationListener.DEFAULT_ORDER + 1;
    }

    @Override
    public void onApplicationEvent(ApplicationEnvironmentPreparedEvent event) {
        ILoggerFactory factory = LoggerFactory.getILoggerFactory();
        if (factory instanceof LoggerContext ctx) install(ctx);
    }

    /** @return 새로 감싼 appender 수 */
    static int install(LoggerContext ctx) {
        int wrapped = 0;
        for (Logger logger : ctx.getLoggerList()) {
            for (Iterator<Appender<ILoggingEvent>> it = logger.iteratorForAppenders(); it.hasNext(); ) {
                if (!(it.next() instanceof OutputStreamAppender<ILoggingEvent> out)) continue;
                Encoder<ILoggingEvent> encoder = out.getEncoder();
                if (encoder == null || encoder instanceof LineSafeEncoder) continue;
                LineSafeEncoder safe = new LineSafeEncoder(encoder);
                safe.start();
                out.setEncoder(safe);
                wrapped++;
            }
        }
        return wrapped;
    }
}
