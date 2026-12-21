package com.heapdump.analyzer.service.promptsecurity;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

/**
 * Prompt Security REST 호출 — {@link HttpURLConnection} (2026-12-21).
 *
 * <p>기존 외부 호출(LLM·RAG)과 같은 규약: 연결·읽기 시간 초과, SSL 검증 토글({@code openConnection()} 직후 분기),
 * 응답 읽기 상한. 인증은 {@code APP-ID} 헤더(가이드 1.1). 판정 해석은 {@link PsResponseParser} 가 한다.
 *
 * <p>⚠ APP-ID·본문은 예외 메시지·로그에 싣지 않는다.
 */
final class PromptSecurityClient {

    /** {@code /api/protect} 응답은 수 KB — 넉넉히 1MB. */
    static final int PROTECT_MAX_BYTES = 1024 * 1024;
    /** 파일 결과 조회는 {@code content}(추출 텍스트 전체)를 함께 돌려준다 — 첨부 상한 5MB 기준으로 16MB. */
    static final int FILE_RESULT_MAX_BYTES = 16 * 1024 * 1024;

    private static final SecureRandom RANDOM = new SecureRandom();

    /** 호출 1회에 쓰는 연결 설정 스냅샷(설정 변경과 경합하지 않게 값으로 넘긴다). */
    static final class Conn {
        final String appId;
        final int connectMs;
        final int readMs;
        final boolean sslVerify;
        Conn(String appId, int connectMs, int readMs, boolean sslVerify) {
            this.appId = appId;
            this.connectMs = connectMs;
            this.readMs = readMs;
            this.sslVerify = sslVerify;
        }
    }

    /** HTTP 결과. 연결·읽기 자체가 실패하면 {@code failure} 에 앱 코드가 들어간다. */
    static final class Result {
        final int status;
        final String body;
        final PsVerdict failure;
        Result(int status, String body, PsVerdict failure) {
            this.status = status;
            this.body = body;
            this.failure = failure;
        }
    }

    private PromptSecurityClient() {}

    /** {@code POST /api/protect} — JSON 본문. */
    static Result postJson(String url, String json, Conn c) {
        HttpURLConnection conn = null;
        try {
            conn = open(url, c);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            byte[] payload = json.getBytes(StandardCharsets.UTF_8);
            // ⚠ setFixedLengthStreamingMode 를 쓰지 않는다 — 스트리밍 모드에서는 401 응답의 본문(reason)을 읽지 못한다
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
            }
            return read(conn, PROTECT_MAX_BYTES);
        } catch (IOException | RuntimeException e) {
            return new Result(0, null, failureOf(e));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** {@code POST /api/sanitizeFile} — multipart/form-data({@code file} + 선택 {@code policy_name}). */
    static Result postFile(String url, String filename, String mediaType, byte[] data, String policyName, Conn c) {
        HttpURLConnection conn = null;
        try {
            String boundary = "----PromptSecurity" + Long.toHexString(RANDOM.nextLong()) + Long.toHexString(RANDOM.nextLong());
            ByteArrayOutputStream body = new ByteArrayOutputStream(data.length + 512);
            String ct = safeMediaType(mediaType);
            body.write(("--" + boundary + "\r\n" + filePartHeader(safeFilename(filename), ct)).getBytes(StandardCharsets.UTF_8));
            body.write(data);
            body.write("\r\n".getBytes(StandardCharsets.UTF_8));
            if (policyName != null && !policyName.trim().isEmpty()) {
                body.write(("--" + boundary + "\r\n"
                        + "Content-Disposition: form-data; name=\"policy_name\"\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                body.write(policyName.trim().getBytes(StandardCharsets.UTF_8));
                body.write("\r\n".getBytes(StandardCharsets.UTF_8));
            }
            body.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
            byte[] payload = body.toByteArray();

            conn = open(url, c);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
            }
            return read(conn, PROTECT_MAX_BYTES);
        } catch (IOException | RuntimeException e) {
            return new Result(0, null, failureOf(e));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** {@code GET /api/sanitizeFile?jobId=…}. */
    static Result getFileResult(String url, String jobId, Conn c) {
        HttpURLConnection conn = null;
        try {
            String sep = url.contains("?") ? "&" : "?";
            conn = open(url + sep + "jobId=" + URLEncoder.encode(jobId, StandardCharsets.UTF_8), c);
            conn.setRequestMethod("GET");
            return read(conn, FILE_RESULT_MAX_BYTES);
        } catch (IOException | RuntimeException e) {
            return new Result(0, null, failureOf(e));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static HttpURLConnection open(String url, Conn c) throws IOException {
        URI uri;
        try {
            uri = URI.create(url.trim());
        } catch (IllegalArgumentException e) {
            throw new IOException("URL 형식 오류");
        }
        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https")) || uri.getHost() == null) {
            throw new IOException("http(s) URL 이 아닙니다");
        }
        HttpURLConnection conn = (HttpURLConnection) uri.toURL().openConnection();
        if (!c.sslVerify && conn instanceof javax.net.ssl.HttpsURLConnection) {
            disableSslVerification((javax.net.ssl.HttpsURLConnection) conn);
        }
        conn.setConnectTimeout(c.connectMs);
        conn.setReadTimeout(c.readMs);
        conn.setInstanceFollowRedirects(false);
        conn.setUseCaches(false);
        conn.setRequestProperty("APP-ID", c.appId);
        conn.setRequestProperty("Accept", "application/json");
        return conn;
    }

    private static Result read(HttpURLConnection conn, int maxBytes) throws IOException {
        int code = conn.getResponseCode();
        InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        if (in == null) return new Result(code, "", null);
        try (InputStream is = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            int total = 0;
            while ((n = is.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) {
                    return new Result(code, null, PsVerdict.error("PS_BAD_RESPONSE", code,
                            "응답이 너무 큽니다(" + (maxBytes / 1024) + "KB 초과)"));
                }
                out.write(buf, 0, n);
            }
            return new Result(code, out.toString(StandardCharsets.UTF_8), null);
        }
    }

    static PsVerdict failureOf(Exception e) {
        if (e instanceof java.net.SocketTimeoutException) return PsVerdict.error("PS_TIMEOUT", 0, "응답 시간 초과");
        if (e instanceof java.net.ConnectException) return PsVerdict.error("PS_CONNECT", 0, "연결 실패: " + PsResponseParser.clip(e.getMessage()));
        if (e instanceof java.net.UnknownHostException) return PsVerdict.error("PS_CONNECT", 0, "호스트를 찾을 수 없음: " + PsResponseParser.clip(e.getMessage()));
        if (e instanceof javax.net.ssl.SSLException) return PsVerdict.error("PS_CONNECT", 0, "TLS 오류: " + PsResponseParser.clip(e.getMessage()));
        return PsVerdict.error("PS_IO", 0, e.getClass().getSimpleName() + ": " + PsResponseParser.clip(e.getMessage()));
    }

    /**
     * 업로드 요청(외부 PS 로 보내는 multipart)의 파일 파트 머리 — 응답 헤더가 아니다.
     * {@code safeName} 은 {@link #safeFilename} 을 거친 ASCII 값이어야 한다(따옴표·개행 없음).
     */
    static String filePartHeader(String safeName, String contentType) {
        return String.format("Content-Disposition: form-data; name=\"file\"; filename=\"%s\"\r\nContent-Type: %s\r\n\r\n",
                safeName, contentType);
    }

    /** multipart 파일명 — 따옴표·개행이 헤더를 깨지 않게 ASCII 안전 문자만 남긴다(확장자는 유지돼 PS 가 형식을 안다). */
    static String safeFilename(String name) {
        String n = name == null || name.trim().isEmpty() ? "file" : name.trim();
        int slash = Math.max(n.lastIndexOf('/'), n.lastIndexOf('\\'));
        if (slash >= 0) n = n.substring(slash + 1);
        String s = n.replaceAll("[^A-Za-z0-9._-]", "_");
        if (s.length() > 120) s = s.substring(s.length() - 120);
        return s.isEmpty() ? "file" : s;
    }

    private static String safeMediaType(String mt) {
        if (mt != null && mt.matches("[A-Za-z0-9.+-]+/[A-Za-z0-9.+-]+")) return mt;
        return "application/octet-stream";
    }

    /** 자체 서명 인증서 환경용 — LlmConfigService·RagService 와 같은 토글. 운영 권장은 truststore 등록 후 검증 ON. */
    private static void disableSslVerification(javax.net.ssl.HttpsURLConnection conn) {
        try {
            javax.net.ssl.TrustManager[] trustAll = new javax.net.ssl.TrustManager[]{ new javax.net.ssl.X509TrustManager() {
                public java.security.cert.X509Certificate[] getAcceptedIssuers() { return new java.security.cert.X509Certificate[0]; }
                public void checkClientTrusted(java.security.cert.X509Certificate[] c, String s) { /* 검증 생략 — SSL 토글 OFF */ }
                public void checkServerTrusted(java.security.cert.X509Certificate[] c, String s) { /* 검증 생략 — SSL 토글 OFF */ }
            }};
            javax.net.ssl.SSLContext sc = javax.net.ssl.SSLContext.getInstance("TLS");
            sc.init(null, trustAll, new SecureRandom());
            conn.setSSLSocketFactory(sc.getSocketFactory());
            conn.setHostnameVerifier((hostname, session) -> true);
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger(PromptSecurityClient.class)
                    .warn("[PromptSecurity] SSL 검증 해제 실패: {}", e.toString());
        }
    }
}
