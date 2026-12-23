package com.heapdump.analyzer.logging;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.LoggerContextVO;
import ch.qos.logback.classic.spi.StackTraceElementProxy;
import ch.qos.logback.core.encoder.Encoder;
import ch.qos.logback.core.encoder.EncoderBase;
import org.slf4j.Marker;
import org.slf4j.event.KeyValuePair;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 로그 한 건이 한 줄을 벗어나지 못하게 한다 (보안 조치 S6-002, 2026-12-23 — BACKEND_NOTES.md 함정 134).
 *
 * <p>메시지와 예외 문구에 든 줄바꿈은 글자 {@code \n} 으로, 나머지 제어문자는 {@code _} 로 바꾼 뒤 원래 인코더에 넘긴다.
 * 종전에는 로그인하지 않은 요청의 깨진 쿼리({@code ?a=%0a…%ZZ})만으로 Tomcat 예외 문구가 줄을 바꿔,
 * {@code [User] action=delete … by=admin} 같은 가짜 감사 줄을 만들 수 있었다. 스택 추적의 {@code \tat …} 줄바꿈은 그대로다.
 *
 * <p>로그 패턴이 아니라 여기서 막는 이유: 패턴은 {@code application.properties} 에 있고 그 파일은 git 에 실리지 않아
 * 사내망·k8s 처럼 자기 설정을 쓰는 곳에는 전달되지 않는다. 호출부 250여 곳의 {@code getMessage()} 도 한 번에 덮는다.
 */
final class LineSafeEncoder extends EncoderBase<ILoggingEvent> {

    private final Encoder<ILoggingEvent> delegate;

    LineSafeEncoder(Encoder<ILoggingEvent> delegate) {
        this.delegate = delegate;
        setContext(delegate.getContext());
    }

    @Override public byte[] headerBytes() { return delegate.headerBytes(); }
    @Override public byte[] footerBytes() { return delegate.footerBytes(); }
    @Override public boolean isStateful() { return delegate.isStateful(); }
    @Override public byte[] encode(ILoggingEvent event) { return delegate.encode(new SafeEvent(event)); }

    @Override
    public void start() {
        if (!delegate.isStarted()) delegate.start();
        super.start();
    }

    @Override
    public void stop() {
        super.stop();
        delegate.stop();
    }

    /** 바꿀 것이 없으면 받은 문자열을 그대로 돌려준다(대부분의 로그). */
    static String oneLine(String s) {
        if (s == null) return null;
        int i = 0, n = s.length();
        while (i < n && !unsafe(s.charAt(i))) i++;
        if (i == n) return s;
        StringBuilder sb = new StringBuilder(n + 16).append(s, 0, i);
        for (; i < n; i++) {
            char c = s.charAt(i);
            if (!unsafe(c)) sb.append(c);
            else if (c == '\n') sb.append("\\n");
            else if (c == '\r') sb.append("\\r");
            else if (c == 0x85 || c == 0x2028 || c == 0x2029) sb.append("\\n");
            else sb.append('_');   // ESC 등 — 터미널 제어 문자열
        }
        return sb.toString();
    }

    private static boolean unsafe(char c) {
        return (c < 0x20 && c != '\t') || (c >= 0x7f && c <= 0x9f) || c == 0x2028 || c == 0x2029;
    }

    private static final class SafeEvent implements ILoggingEvent {
        private final ILoggingEvent e;

        SafeEvent(ILoggingEvent e) { this.e = e; }

        @Override public String getFormattedMessage() { return oneLine(e.getFormattedMessage()); }
        @Override public String getMessage() { return oneLine(e.getMessage()); }
        @Override public IThrowableProxy getThrowableProxy() { return SafeThrowable.of(e.getThrowableProxy()); }
        @Override public String getThreadName() { return oneLine(e.getThreadName()); }

        @Override public Level getLevel() { return e.getLevel(); }
        @Override public Object[] getArgumentArray() { return e.getArgumentArray(); }
        @Override public String getLoggerName() { return e.getLoggerName(); }
        @Override public LoggerContextVO getLoggerContextVO() { return e.getLoggerContextVO(); }
        @Override public StackTraceElement[] getCallerData() { return e.getCallerData(); }
        @Override public boolean hasCallerData() { return e.hasCallerData(); }
        @Override public List<Marker> getMarkerList() { return e.getMarkerList(); }
        @Override public Map<String, String> getMDCPropertyMap() { return e.getMDCPropertyMap(); }
        @SuppressWarnings("deprecation")
        @Override public Map<String, String> getMdc() { return e.getMdc(); }
        @Override public long getTimeStamp() { return e.getTimeStamp(); }
        @Override public int getNanoseconds() { return e.getNanoseconds(); }
        @Override public Instant getInstant() { return e.getInstant(); }
        @Override public long getSequenceNumber() { return e.getSequenceNumber(); }
        @Override public List<KeyValuePair> getKeyValuePairs() { return e.getKeyValuePairs(); }
        @Override public void prepareForDeferredProcessing() { e.prepareForDeferredProcessing(); }
    }

    /** 원인·억제된 예외까지 문구만 바꿔 보여 준다. 호출될 때 감싸므로 순환 참조도 {@link #isCyclic} 판정을 그대로 따른다. */
    private static final class SafeThrowable implements IThrowableProxy {
        private final IThrowableProxy t;

        private SafeThrowable(IThrowableProxy t) { this.t = t; }

        static IThrowableProxy of(IThrowableProxy t) { return t == null ? null : new SafeThrowable(t); }

        @Override public String getMessage() { return oneLine(t.getMessage()); }
        @Override public String getOverridingMessage() { return oneLine(t.getOverridingMessage()); }
        @Override public String getClassName() { return t.getClassName(); }
        @Override public StackTraceElementProxy[] getStackTraceElementProxyArray() { return t.getStackTraceElementProxyArray(); }
        @Override public int getCommonFrames() { return t.getCommonFrames(); }
        @Override public IThrowableProxy getCause() { return of(t.getCause()); }
        @Override public boolean isCyclic() { return t.isCyclic(); }

        @Override
        public IThrowableProxy[] getSuppressed() {
            IThrowableProxy[] src = t.getSuppressed();
            if (src == null || src.length == 0) return src;
            IThrowableProxy[] out = new IThrowableProxy[src.length];
            for (int i = 0; i < src.length; i++) out[i] = of(src[i]);
            return out;
        }
    }
}
