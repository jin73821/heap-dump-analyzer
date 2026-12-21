package com.heapdump.analyzer.service.promptsecurity;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;

/**
 * Prompt Security 응답 해석 — 순수 함수 모음 (2026-12-21, 가이드 v1.7 3.2·4.3·5절).
 *
 * <p>⚠ <b>{@code status} 를 필수로 보지 않는다</b> — 가이드 3.2.2.7 Detect 응답에는 {@code status} 가 없다.
 * {@code "failed"} 일 때만 오류다. 필수로 보면 운영(Detect) 응답 전부가 오류로 처리된다.
 * <p>⚠ action 은 섹션({@code result.prompt}/{@code result.response})에서 읽고, 섹션이 없으면({@code null} — Detect 응답)
 * {@code result.action} 을 본다.
 */
public final class PsResponseParser {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int REASON_MAX = 200;

    private PsResponseParser() {}

    /** {@code /api/protect} 응답 → 판정. */
    public static PsVerdict parseProtect(int http, String body, PsVerdict.Target target) {
        if (http != 200) return httpError(http, body);
        JsonNode root = readTree(body);
        if (root == null || !root.isObject()) return PsVerdict.error("PS_BAD_RESPONSE", http, "응답이 JSON 객체가 아닙니다");
        if ("failed".equalsIgnoreCase(text(root.get("status")))) {
            return PsVerdict.error("PS_FAILED", http, clip(text(root.get("reason"))));
        }
        JsonNode result = root.get("result");
        if (result == null || !result.isObject()) return PsVerdict.error("PS_BAD_RESPONSE", http, "result 필드가 없습니다");

        String sectionName = target == PsVerdict.Target.RESPONSE ? "response" : "prompt";
        JsonNode section = result.get(sectionName);
        boolean hasSection = section != null && section.isObject();
        String action = hasSection ? text(section.get("action")) : null;
        if (action == null) action = text(result.get("action"));
        boolean monitorOnly = result.path("monitor_only").asBoolean(false);
        List<String> violations = strings(hasSection ? section.get("violations") : result.get("violations"));
        String id = text(result.get("prompt_response_id"));
        long latency = result.has("totalLatency") && result.get("totalLatency").isNumber()
                ? result.get("totalLatency").asLong() : -1;

        if (action == null) return PsVerdict.error("PS_BAD_RESPONSE", http, "action 필드가 없습니다");
        switch (action.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "log":
                return new PsVerdict(PsVerdict.Kind.LOG, null, monitorOnly, violations, id, latency, http, null, null);
            case "modify": {
                String modified = hasSection ? text(section.get("modified_text")) : null;
                if (modified == null || modified.isEmpty()) {
                    return new PsVerdict(PsVerdict.Kind.ERROR, null, monitorOnly, violations, id, latency, http,
                            "PS_BAD_RESPONSE", "action=modify 인데 modified_text 가 없습니다");
                }
                return new PsVerdict(PsVerdict.Kind.MODIFY, modified, monitorOnly, violations, id, latency, http, null, null);
            }
            case "block":
                return new PsVerdict(PsVerdict.Kind.BLOCK, null, monitorOnly, violations, id, latency, http, null, null);
            default:
                return new PsVerdict(PsVerdict.Kind.ERROR, null, monitorOnly, violations, id, latency, http,
                        "PS_BAD_RESPONSE", clip("알 수 없는 action: " + action));
        }
    }

    /** 파일 업로드(POST) 응답 → jobId. 실패면 {@link JobStart#error}. */
    public static JobStart parseJobStart(int http, String body) {
        if (http != 200) return new JobStart(null, httpError(http, body));
        JsonNode root = readTree(body);
        if (root == null || !root.isObject()) {
            return new JobStart(null, PsVerdict.error("PS_BAD_RESPONSE", http, "업로드 응답이 JSON 객체가 아닙니다"));
        }
        String id = text(root.get("jobId"));
        if (id == null) id = text(root.get("job_id"));   // 가이드 본문은 job_id, 응답 표는 jobId — 둘 다 받는다
        if (id == null || id.trim().isEmpty()) {
            return new JobStart(null, PsVerdict.error("PS_BAD_RESPONSE", http, "업로드 응답에 jobId 가 없습니다"));
        }
        return new JobStart(id.trim(), null);
    }

    /**
     * 파일 결과 조회(GET) 응답. {@code status != done} 이면 {@link FilePoll#done} 이 false(계속 기다린다).
     * {@code content} 는 쓰지 않는다 — log 면 원본을 그대로 LLM 에 넘기고, block 이면 전달하지 않는다(가이드 4.3.1).
     */
    public static FilePoll parseFilePoll(int http, String body) {
        if (http != 200) return new FilePoll(true, httpError(http, body));
        JsonNode root = readTree(body);
        if (root == null || !root.isObject()) {
            return new FilePoll(true, PsVerdict.error("PS_BAD_RESPONSE", http, "결과 응답이 JSON 객체가 아닙니다"));
        }
        if ("failed".equalsIgnoreCase(text(root.get("status")))) {
            return new FilePoll(true, PsVerdict.error("PS_FAILED", http, clip(text(root.get("reason")))));
        }
        if (!"done".equalsIgnoreCase(text(root.get("status")))) return new FilePoll(false, null);
        JsonNode meta = root.get("metadata");
        String action = meta != null && meta.isObject() ? text(meta.get("action")) : null;
        List<String> violations = strings(meta != null ? meta.get("violations") : null);
        if ("log".equalsIgnoreCase(action)) {
            return new FilePoll(true, new PsVerdict(PsVerdict.Kind.LOG, null, false, violations, null, -1, http, null, null));
        }
        if ("block".equalsIgnoreCase(action)) {
            return new FilePoll(true, new PsVerdict(PsVerdict.Kind.BLOCK, null, false, violations, null, -1, http, null, null));
        }
        return new FilePoll(true, PsVerdict.error("PS_BAD_RESPONSE", http,
                action == null ? "metadata.action 필드가 없습니다" : clip("알 수 없는 파일 action: " + action)));
    }

    /** HTTP 오류 → 앱 코드. 가이드 5절: 400 요청 오류 / 401 APP-ID 인증 실패 / 429 요청 한도 / 500 서버 오류. */
    static PsVerdict httpError(int http, String body) {
        String code;
        if (http == 400) code = "PS_BAD_REQUEST";
        else if (http == 401 || http == 403) code = "PS_AUTH";
        else if (http == 429) code = "PS_RATE_LIMIT";
        else if (http >= 500) code = "PS_SERVER";
        else code = "PS_HTTP";
        return PsVerdict.error(code, http, reasonOf(body, http));
    }

    /** 오류 본문의 {@code reason}(가이드 5절 — 모든 오류 응답에 있다). JSON 이 아니면 본문 앞부분. */
    static String reasonOf(String body, int http) {
        if (body == null || body.trim().isEmpty()) return "HTTP " + http;
        JsonNode root = readTree(body);
        if (root != null && root.isObject()) {
            String r = text(root.get("reason"));
            if (r != null && !r.isEmpty()) return clip(r);
        }
        return clip(body.trim());
    }

    private static JsonNode readTree(String body) {
        if (body == null || body.trim().isEmpty()) return null;
        try {
            return MAPPER.readTree(body);
        } catch (JacksonException e) {
            return null;
        }
    }

    private static String text(JsonNode n) {
        if (n == null || n.isNull() || n.isMissingNode()) return null;
        return n.isTextual() ? n.asText() : n.toString();
    }

    private static List<String> strings(JsonNode arr) {
        List<String> out = new ArrayList<>();
        if (arr == null || !arr.isArray()) return out;
        for (JsonNode n : arr) {
            String s = text(n);
            if (s != null && !s.isEmpty()) out.add(clip(s));
        }
        return out;
    }

    /** 한 줄·길이 제한 — 로그 주입(개행)과 과도한 길이를 막는다. */
    static String clip(String s) {
        if (s == null) return null;
        String one = s.replaceAll("[\\r\\n\\t]+", " ");
        return one.length() <= REASON_MAX ? one : one.substring(0, REASON_MAX) + "…";
    }

    /** 업로드 결과. */
    public static final class JobStart {
        public final String jobId;
        public final PsVerdict error;
        JobStart(String jobId, PsVerdict error) { this.jobId = jobId; this.error = error; }
    }

    /** 결과 조회 1회. {@code done} 이 true 면 {@code verdict} 가 최종 판정(오류 포함). */
    public static final class FilePoll {
        public final boolean done;
        public final PsVerdict verdict;
        FilePoll(boolean done, PsVerdict verdict) { this.done = done; this.verdict = verdict; }
    }
}
