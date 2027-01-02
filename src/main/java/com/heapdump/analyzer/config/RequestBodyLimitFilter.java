package com.heapdump.analyzer.config;

import com.heapdump.analyzer.util.ClientIp;
import com.heapdump.analyzer.util.RequestBodyTooLargeException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpMethod;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;

/**
 * 요청 본문 크기 상한 (보안 조치 S7-002, 2027-01-02).
 *
 * <p>{@code @RequestBody} 는 본문을 통째로 메모리에 읽는다. 상한이 없어 로그인 없이 쓰는 계정 신청 API 에 100MB 를 한 번 보내면
 * 512MB 힙이 고갈됐다. Tomcat 의 {@code maxPostSize} 는 폼 본문에만 적용된다.
 *
 * <ul>
 *   <li>{@code Content-Length} 가 상한을 넘으면 본문을 읽지 않고 413.</li>
 *   <li>길이를 밝히지 않은 요청(chunked)은 읽는 도중 상한을 넘는 순간 {@link RequestBodyTooLargeException} 으로 끊는다.</li>
 *   <li>multipart 는 대상이 아니다 — {@link MultipartGuardFilter} 와 업로드 상한이 맡는다.</li>
 * </ul>
 *
 * <p>⚠ 시큐리티 필터가 아니라 <b>서블릿 필터로 그보다 앞에</b> 둔다({@link RequestBodyLimitConfig}). Spring 의 {@code FormContentFilter} 가
 * PUT·PATCH·DELETE 폼 본문을 인증보다 먼저 통째로 읽기 때문이다.
 *
 * <p>⚠ 로그인 없이 부르는 JSON API 를 새로 만들면 {@link #PUBLIC_JSON_PATHS} 에, 4MB 넘는 본문을 받는 API 는 {@link #RULES} 에 넣는다.
 */
public class RequestBodyLimitFilter extends OncePerRequestFilter {

    private static final Logger logger = LoggerFactory.getLogger(RequestBodyLimitFilter.class);

    static final long KB = 1024, MB = 1024 * KB;

    /** 인증 전에 본문을 읽는 경로. 계정 신청은 사유 500자가 가장 길다. */
    static final long PUBLIC_MAX = 16 * KB;
    /** 폼 — 로그인·OTP·비밀번호 변경·로그아웃뿐이라 짧다. */
    static final long FORM_MAX = 64 * KB;
    /** 나머지 전부. 파일명 수만 건의 일괄 작업과 분석 결과를 실은 AI 요청까지 들어간다. */
    static final long DEFAULT_MAX = 4 * MB;
    /** 채팅(첨부 없이) — 클라이언트가 지난 대화를 함께 보낸다. */
    static final long CHAT_MAX = 8 * MB;
    /** 채팅(첨부 허용) — 첨부 합계 20MB({@code ChatAttachments.MAX_TOTAL_BYTES})가 base64 로 약 28MB 가 된다. */
    static final long CHAT_ATTACH_MAX = 32 * MB;
    /** 메모 — 저장 상한 10MB 에 JSON 이스케이프 여유. */
    static final long MEMO_MAX = 16 * MB;
    /** 누수 규칙 가져오기(ADMIN) — 최대 1만 행. */
    static final long RULE_IMPORT_MAX = 16 * MB;

    static final String[] PUBLIC_JSON_PATHS = { "/api/account-requests" };

    private record Rule(RequestMatcher matcher, long max) {}

    private static final List<Rule> RULES = new ArrayList<>();
    static {
        for (String p : PUBLIC_JSON_PATHS) rule(p, PUBLIC_MAX);
        rule("/api/account/memo", MEMO_MAX);
        rule("/api/admin/leak-rules/library/import", RULE_IMPORT_MAX);
        rule("/api/admin/leak-rules/fallback/import", RULE_IMPORT_MAX);
    }
    private static void rule(String path, long max) {
        RULES.add(new Rule(PathPatternRequestMatcher.pathPattern(HttpMethod.POST, path), max));
    }

    /** 채팅 — 첨부는 세션 채팅만 받는다. */
    static final String SESSION_CHAT_PATH = "/api/ai-chat/sessions/*/stream";
    private static final RequestMatcher SESSION_CHAT = PathPatternRequestMatcher.pathPattern(HttpMethod.POST, SESSION_CHAT_PATH);
    private static final RequestMatcher CHAT = PathPatternRequestMatcher.pathPattern(HttpMethod.POST, "/api/llm/chat/**");

    private final BooleanSupplier attachmentsEnabled;

    public RequestBodyLimitFilter(BooleanSupplier attachmentsEnabled) {
        this.attachmentsEnabled = attachmentsEnabled;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        long declared = req.getContentLengthLong();
        boolean chunked = declared < 0 && req.getHeader("Transfer-Encoding") != null;
        if ((declared <= 0 && !chunked) || MultipartGuardFilter.isMultipart(req)) {
            chain.doFilter(req, res);
            return;
        }
        long max = limitFor(req);
        if (declared > max) {
            reject(req, res, max, declared);
            return;
        }
        if (!chunked) {          // Tomcat 은 밝힌 길이까지만 읽는다
            chain.doFilter(req, res);
            return;
        }
        LimitedRequest limited = new LimitedRequest(req, max);
        try {
            chain.doFilter(limited, res);
        } catch (IOException | ServletException | RuntimeException e) {
            // 컨트롤러 밖(FormContentFilter 등)에서 읽다 넘친 경우. 컨트롤러 안은 GlobalExceptionHandler 가 413 으로 답한다
            if (!limited.exceeded() || res.isCommitted()) throw e;
            reject(req, res, max, -1);
        }
    }

    long limitFor(HttpServletRequest req) {
        for (Rule r : RULES) if (r.matcher().matches(req)) return r.max();
        if (isForm(req)) return FORM_MAX;
        if (SESSION_CHAT.matches(req)) return attachmentsEnabled.getAsBoolean() ? CHAT_ATTACH_MAX : CHAT_MAX;
        if (CHAT.matches(req)) return CHAT_MAX;
        return DEFAULT_MAX;
    }

    private static boolean isForm(HttpServletRequest req) {
        String ct = req.getContentType();
        return ct != null && ct.toLowerCase(Locale.ROOT).startsWith("application/x-www-form-urlencoded");
    }

    private static void reject(HttpServletRequest req, HttpServletResponse res, long max, long declared) {
        logger.warn("[Security] action=body-rejected path={} method={} limit={} contentLength={} ip={}",
                req.getRequestURI(), req.getMethod(), max, declared, ClientIp.resolve(req));
        res.setHeader("Connection", "close");   // 남은 본문을 읽느라 붙잡히지 않게 한다
        SecurityConfig.writeApiError(res, HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE,
                RequestBodyTooLargeException.CODE, RequestBodyTooLargeException.MESSAGE);
    }

    /** 읽은 바이트를 세다가 상한을 넘으면 끊는 요청. */
    private static final class LimitedRequest extends HttpServletRequestWrapper {
        private final long max;
        private LimitedStream stream;
        private BufferedReader reader;

        LimitedRequest(HttpServletRequest req, long max) { super(req); this.max = max; }

        boolean exceeded() { return stream != null && stream.exceeded; }

        @Override public ServletInputStream getInputStream() throws IOException {
            if (stream == null) stream = new LimitedStream(super.getInputStream(), max);
            return stream;
        }

        @Override public BufferedReader getReader() throws IOException {
            if (reader == null) {
                String enc = getCharacterEncoding();
                reader = new BufferedReader(new InputStreamReader(getInputStream(),
                        enc != null ? Charset.forName(enc) : StandardCharsets.ISO_8859_1));
            }
            return reader;
        }
    }

    private static final class LimitedStream extends ServletInputStream {
        private final ServletInputStream in;
        private final long max;
        private long read;
        private volatile boolean exceeded;

        LimitedStream(ServletInputStream in, long max) { this.in = in; this.max = max; }

        private int count(int n) throws IOException {
            if (n > 0 && (read += n) > max) {
                exceeded = true;
                throw new RequestBodyTooLargeException();
            }
            return n;
        }

        @Override public int read() throws IOException {
            int b = in.read();
            if (b >= 0) count(1);
            return b;
        }
        @Override public int read(byte[] b, int off, int len) throws IOException { return count(in.read(b, off, len)); }
        @Override public int available() throws IOException { return in.available(); }
        @Override public void close() throws IOException { in.close(); }
        @Override public boolean isFinished() { return in.isFinished(); }
        @Override public boolean isReady() { return in.isReady(); }
        @Override public void setReadListener(ReadListener l) { in.setReadListener(l); }
    }
}
