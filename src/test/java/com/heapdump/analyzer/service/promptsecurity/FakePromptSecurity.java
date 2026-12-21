package com.heapdump.analyzer.service.promptsecurity;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * 테스트용 가짜 Prompt Security — JDK HttpServer 로 {@code /api/protect} 와 {@code /api/sanitizeFile} 을 흉내 낸다.
 * 응답 모양은 가이드 v1.7 3.2.2·4.3.2 와 같다(값은 합성).
 */
public final class FakePromptSecurity implements AutoCloseable {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** {@code /api/protect} 요청 1건. */
    public static final class Call {
        public final String appId;
        /** "prompt" 또는 "response". */
        public final String field;
        public final String text;
        public final String user;
        Call(String appId, String field, String text, String user) {
            this.appId = appId;
            this.field = field;
            this.text = text;
            this.user = user;
        }
        public boolean isPrompt() { return "prompt".equals(field); }
    }

    /** 응답 1건. */
    public static final class Reply {
        final int status;
        final String body;
        final long delayMs;
        Reply(int status, String body, long delayMs) {
            this.status = status;
            this.body = body;
            this.delayMs = delayMs;
        }
        public Reply delayed(long ms) { return new Reply(status, body, ms); }
    }

    private final HttpServer server;
    public final List<Call> calls = Collections.synchronizedList(new ArrayList<>());
    public final List<String> uploads = Collections.synchronizedList(new ArrayList<>());
    public final AtomicInteger polls = new AtomicInteger();
    public volatile Function<Call, Reply> protect = c -> log(c);
    public volatile Function<String, Reply> upload = raw -> new Reply(200, "{\"jobId\":\"job-1\"}", 0);
    /** GET 응답 순서. 비면 {@link #fileDefault}. */
    public final ConcurrentLinkedQueue<Reply> fileResults = new ConcurrentLinkedQueue<>();
    public volatile Reply fileDefault = fileDone("log");

    public FakePromptSecurity() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/protect", this::onProtect);
        server.createContext("/api/sanitizeFile", this::onFile);
        server.start();
    }

    public String protectUrl() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/api/protect"; }
    public String fileUrl() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/api/sanitizeFile"; }

    public List<Call> promptCalls() {
        synchronized (calls) {
            List<Call> out = new ArrayList<>();
            for (Call c : calls) if (c.isPrompt()) out.add(c);
            return out;
        }
    }

    public List<Call> responseCalls() {
        synchronized (calls) {
            List<Call> out = new ArrayList<>();
            for (Call c : calls) if (!c.isPrompt()) out.add(c);
            return out;
        }
    }

    @Override
    public void close() { server.stop(0); }

    // ── 응답 만들기 ─────────────────────────────────────────────

    public static Reply log(Call c) { return section(c, "log", null, "[]", false); }

    public static Reply modify(Call c, String modified) {
        return section(c, "modify", modified, "[\"Sensitive Data\"]", false);
    }

    public static Reply block(Call c) {
        return section(c, "block", "Blocked due to policy violations", "[\"Regex\"]", false);
    }

    /** 가이드 3.2.2.7 모양 — status 없음, 섹션 null, monitor_only=true. */
    public static Reply detectLog() {
        return new Reply(200, "{\"result\":{\"action\":\"log\",\"latency\":0,\"prompt\":null,\"response\":null,"
                + "\"user\":\"u\",\"user_groups\":[],\"prompt_response_id\":\"prid-detect\",\"monitor_only\":true,"
                + "\"totalLatency\":16,\"ruleInfo\":{}},\"ruleInfo\":{}}", 0);
    }

    public static Reply error(int status, String reason) {
        return new Reply(status, "{\"status\":\"failed\",\"reason\":\"" + reason + "\"}", 0);
    }

    public static Reply fileDone(String action) {
        return new Reply(200, "{\"status\":\"done\",\"content\":\"text\",\"metadata\":{\"action\":\"" + action + "\","
                + "\"violations\":" + ("block".equals(action) ? "[\"Regex\"]" : "[]") + ",\"findings\":{}}}", 0);
    }

    public static Reply filePending() {
        return new Reply(200, "{\"status\":\"processing\"}", 0);
    }

    private static Reply section(Call c, String action, String modified, String violations, boolean monitorOnly) {
        String name = c.field;
        String other = "prompt".equals(name) ? "response" : "prompt";
        String sec = "{\"action\":\"" + action + "\",\"findings\":{},\"modified_text\":"
                + (modified == null ? "null" : json(modified)) + ",\"violating_findings\":\"\",\"violations\":" + violations + "}";
        return new Reply(200, "{\"reason\":null,\"result\":{\"action\":\"" + action + "\",\"monitor_only\":" + monitorOnly
                + ",\"" + name + "\":" + sec + ",\"" + other + "\":null,\"prompt_response_id\":\"prid-" + action + "\","
                + "\"totalLatency\":7},\"status\":\"success\"}", 0);
    }

    private static String json(String s) {
        return MAPPER.writeValueAsString(s);
    }

    // ── 핸들러 ─────────────────────────────────────────────────

    private void onProtect(HttpExchange ex) throws IOException {
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        JsonNode n = MAPPER.readTree(body);
        String field = n.has("response") ? "response" : "prompt";
        Call c = new Call(ex.getRequestHeaders().getFirst("APP-ID"), field,
                n.path(field).asText(), n.path("user").asText());
        calls.add(c);
        send(ex, protect.apply(c));
    }

    private void onFile(HttpExchange ex) throws IOException {
        if ("POST".equals(ex.getRequestMethod())) {
            String raw = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1);
            uploads.add(raw);
            send(ex, upload.apply(raw));
            return;
        }
        polls.incrementAndGet();
        Reply r = fileResults.poll();
        send(ex, r != null ? r : fileDefault);
    }

    private static void send(HttpExchange ex, Reply r) throws IOException {
        if (r.delayMs > 0) {
            try {
                Thread.sleep(r.delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        byte[] out = r.body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        try {
            ex.sendResponseHeaders(r.status, out.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(out); }
        } catch (IOException e) {
            // 클라이언트가 시간 초과로 먼저 끊은 경우 — 시험 의도대로다
            ex.close();
        }
    }
}
