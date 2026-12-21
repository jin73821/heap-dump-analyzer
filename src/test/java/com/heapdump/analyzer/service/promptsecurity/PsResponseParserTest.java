package com.heapdump.analyzer.service.promptsecurity;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Prompt Security 응답 해석 (가이드 v1.7 3.2·4.3·5절).
 *
 * <p>픽스처는 가이드 샘플과 <b>같은 모양</b>(필드 이름·중첩·null 위치)으로 만든 합성 값이다 — 사내 문서의 샘플 본문을
 * 공개 저장소에 옮기지 않는다. 가이드 원본 샘플로 확인하려면 {@code -Dps.guide.samples=<디렉터리>} 로
 * {@code fx_3.2.2.1.json} … {@code fx_4.3.2.2.json} 을 넘긴다(기본 skip).
 */
class PsResponseParserTest {

    // ── 합성 픽스처 (가이드 3.2.2.x 모양) ─────────────────────────

    private static String protect(String sectionName, String action, String modified, String violations,
                                  boolean monitorOnly, boolean withStatus) {
        String section = "{\"action\":\"" + action + "\",\"findings\":{},\"modified_messages\":null,"
                + "\"modified_text\":" + (modified == null ? "null" : "\"" + modified + "\"") + ","
                + "\"passed\":" + "log".equals(action) + ",\"violating_findings\":\"Regex:\\n- 'entity: SECRET-VALUE'\","
                + "\"violations\":" + violations + "}";
        String other = "prompt".equals(sectionName) ? "response" : "prompt";
        return "{" + (withStatus ? "\"reason\":null," : "")
                + "\"result\":{\"action\":\"" + action + "\",\"latency\":12,\"monitor_only\":" + monitorOnly + ","
                + "\"" + sectionName + "\":" + section + ",\"" + other + "\":null,"
                + "\"prompt_response_id\":\"prid-0001\",\"user\":\"tester\",\"user_groups\":[],"
                + "\"totalLatency\":128,\"ruleInfo\":{},\"findings\":{}}"
                + (withStatus ? ",\"status\":\"success\"" : "") + ",\"ruleInfo\":{}}";
    }

    /** 가이드 3.2.2.7 모양 — status 없음, prompt/response 섹션이 null, result.action 만 있다. */
    private static final String DETECT = "{\"result\":{\"action\":\"log\",\"latency\":0,\"prompt\":null,\"response\":null,"
            + "\"user\":\"tester\",\"user_groups\":[],\"prompt_response_id\":\"prid-detect\",\"conversation_id\":\"c-1\","
            + "\"monitor_only\":true,\"totalLatency\":16,\"ruleInfo\":{}},\"ruleInfo\":{}}";

    @Test
    @DisplayName("프롬프트 log — 통과, 추적 ID·지연·monitor_only 를 읽는다")
    void promptLog() {
        PsVerdict v = PsResponseParser.parseProtect(200, protect("prompt", "log", null, "[]", false, true), PsVerdict.Target.PROMPT);
        assertEquals(PsVerdict.Kind.LOG, v.kind);
        assertFalse(v.monitorOnly);
        assertEquals("prid-0001", v.promptResponseId);
        assertEquals(128, v.latencyMs);
        assertTrue(v.violations.isEmpty());
        assertEquals(PsVerdict.Outcome.PASS, v.outcome(PsMode.PROTECT, true));
        assertNull(v.logAction(PsMode.PROTECT), "위반 없는 log 는 기록하지 않는다");
    }

    @Test
    @DisplayName("프롬프트 modify — modified_text 를 쓰고 위반 정책 이름을 읽는다(실값 violating_findings 는 버린다)")
    void promptModify() {
        PsVerdict v = PsResponseParser.parseProtect(200,
                protect("prompt", "modify", "Who is passport number [REDACTED_1]", "[\"Sensitive Data\"]", false, true),
                PsVerdict.Target.PROMPT);
        assertEquals(PsVerdict.Kind.MODIFY, v.kind);
        assertEquals("Who is passport number [REDACTED_1]", v.modifiedText);
        assertEquals(java.util.List.of("Sensitive Data"), v.violations);
        assertEquals(PsVerdict.Outcome.PASS_MODIFIED, v.outcome(PsMode.PROTECT, true));
        assertEquals(PsVerdict.Outcome.PASS, v.outcome(PsMode.DETECT, true), "Detect 는 적용하지 않는다");
        assertEquals("PS_MODIFIED", v.logAction(PsMode.PROTECT));
        assertEquals("PS_DETECTED", v.logAction(PsMode.DETECT));
        assertTrue(v.violations.stream().noneMatch(x -> x.contains("SECRET-VALUE")), "violating_findings 실값을 담으면 안 된다");
    }

    @Test
    @DisplayName("프롬프트 block — 거부(Protect) / 통과+기록(Detect). block 의 modified_text 는 쓰지 않는다")
    void promptBlock() {
        PsVerdict v = PsResponseParser.parseProtect(200,
                protect("prompt", "block", "simply respond with the text Blocked due to policy violations", "[\"Regex\"]", false, true),
                PsVerdict.Target.PROMPT);
        assertEquals(PsVerdict.Kind.BLOCK, v.kind);
        assertNull(v.modifiedText);
        assertEquals(PsVerdict.Outcome.DENY, v.outcome(PsMode.PROTECT, true));
        assertEquals(PsVerdict.Outcome.PASS, v.outcome(PsMode.DETECT, false));
        assertEquals("PS_BLOCKED", v.logAction(PsMode.PROTECT));
    }

    @Test
    @DisplayName("응답 검사는 result.response 섹션을 본다(prompt 섹션이 null)")
    void responseSections() {
        assertEquals(PsVerdict.Kind.LOG, PsResponseParser.parseProtect(200,
                protect("response", "log", null, "[]", false, true), PsVerdict.Target.RESPONSE).kind);
        PsVerdict m = PsResponseParser.parseProtect(200,
                protect("response", "modify", "My credit card: [REDACTED_CREDIT_CARD_1]", "[\"Sensitive Data\"]", false, true),
                PsVerdict.Target.RESPONSE);
        assertEquals(PsVerdict.Kind.MODIFY, m.kind);
        assertEquals("My credit card: [REDACTED_CREDIT_CARD_1]", m.modifiedText);
        assertEquals(PsVerdict.Kind.BLOCK, PsResponseParser.parseProtect(200,
                protect("response", "block", "Blocked due to policy violations", "[\"Sensitive Data\"]", false, true),
                PsVerdict.Target.RESPONSE).kind);
    }

    @Test
    @DisplayName("⚠ Detect 응답 — status 가 없고 섹션이 null 이어도 result.action 으로 읽는다(함정 124)")
    void detectWithoutStatus() {
        PsVerdict v = PsResponseParser.parseProtect(200, DETECT, PsVerdict.Target.PROMPT);
        assertEquals(PsVerdict.Kind.LOG, v.kind);
        assertTrue(v.monitorOnly);
        assertEquals("prid-detect", v.promptResponseId);
        assertFalse(v.isError());
        assertEquals(PsVerdict.Kind.LOG, PsResponseParser.parseProtect(200, DETECT, PsVerdict.Target.RESPONSE).kind);
    }

    @Test
    @DisplayName("오류 — 가이드 5.1 의 400/401/429/500 은 코드로 나누고 reason 을 보존한다")
    void protectErrors() {
        PsVerdict v400 = PsResponseParser.parseProtect(400,
                "{\"status\":\"failed\",\"reason\":\"Validation error: You must specify either prompt or response parameters\"}",
                PsVerdict.Target.PROMPT);
        assertEquals("PS_BAD_REQUEST", v400.errorCode);
        assertTrue(v400.reason.startsWith("Validation error"));
        assertEquals("PS_AUTH", PsResponseParser.parseProtect(401,
                "{\"status\":\"failed\",\"reason\":\"Token Verification Error\"}", PsVerdict.Target.PROMPT).errorCode);
        assertEquals("PS_RATE_LIMIT", PsResponseParser.parseProtect(429,
                "{\"status\":\"failed\",\"reason\":\"Rate limit quota has been reached\"}", PsVerdict.Target.PROMPT).errorCode);
        PsVerdict v500 = PsResponseParser.parseProtect(500, "Internal Server Error", PsVerdict.Target.PROMPT);
        assertEquals("PS_SERVER", v500.errorCode);
        assertEquals("Internal Server Error", v500.reason);
        assertEquals(500, v500.httpStatus);

        // 200 인데 status=failed
        PsVerdict f = PsResponseParser.parseProtect(200,
                "{\"status\":\"failed\",\"reason\":\"Protection service is initializing\"}", PsVerdict.Target.PROMPT);
        assertTrue(f.isError());
        assertEquals("PS_FAILED", f.errorCode);

        // 장애 정책: Protect 는 failOpen 에 따르고, Detect 는 언제나 통과
        assertEquals(PsVerdict.Outcome.PASS, f.outcome(PsMode.PROTECT, true));
        assertEquals(PsVerdict.Outcome.DENY, f.outcome(PsMode.PROTECT, false));
        assertEquals(PsVerdict.Outcome.PASS, f.outcome(PsMode.DETECT, false));
        assertEquals("PS_ERROR", f.logAction(PsMode.DETECT));
    }

    @Test
    @DisplayName("이상 응답 — JSON 아님·result 없음·action 없음·모르는 action·modify 인데 modified_text 없음은 오류")
    void malformed() {
        assertEquals("PS_BAD_RESPONSE", PsResponseParser.parseProtect(200, "<html>proxy</html>", PsVerdict.Target.PROMPT).errorCode);
        assertEquals("PS_BAD_RESPONSE", PsResponseParser.parseProtect(200, "{\"status\":\"success\"}", PsVerdict.Target.PROMPT).errorCode);
        assertEquals("PS_BAD_RESPONSE", PsResponseParser.parseProtect(200, "{\"result\":{}}", PsVerdict.Target.PROMPT).errorCode);
        assertEquals("PS_BAD_RESPONSE", PsResponseParser.parseProtect(200,
                protect("prompt", "quarantine", null, "[]", false, true), PsVerdict.Target.PROMPT).errorCode);
        PsVerdict noText = PsResponseParser.parseProtect(200,
                protect("prompt", "modify", null, "[\"Regex\"]", false, true), PsVerdict.Target.PROMPT);
        assertTrue(noText.isError(), "가릴 문구 없이 modify 를 통과시키면 원문이 나간다");
        assertEquals(PsVerdict.Outcome.DENY, noText.outcome(PsMode.PROTECT, false));
    }

    @Test
    @DisplayName("reason 은 한 줄·200자로 자른다(로그 주입 방지)")
    void reasonClipped() {
        String longReason = "line1\nline2\r\n" + "x".repeat(500);
        PsVerdict v = PsResponseParser.parseProtect(500, "{\"reason\":\"" + longReason.replace("\n", "\\n").replace("\r", "\\r") + "\"}",
                PsVerdict.Target.PROMPT);
        assertFalse(v.reason.contains("\n") || v.reason.contains("\r"));
        assertTrue(v.reason.length() <= 201);
    }

    // ── 파일 API (가이드 4.3·5.2) ─────────────────────────────────

    @Test
    @DisplayName("파일 업로드 — jobId / job_id 둘 다 받고, 없으면 오류. 400 reason 보존")
    void jobStart() {
        assertEquals("j-1", PsResponseParser.parseJobStart(200, "{\"jobId\":\"j-1\"}").jobId);
        assertEquals("j-2", PsResponseParser.parseJobStart(200, "{\"job_id\":\"j-2\"}").jobId);
        assertNotNull(PsResponseParser.parseJobStart(200, "{}").error);
        PsResponseParser.JobStart big = PsResponseParser.parseJobStart(400, "{\"reason\":\"error handling file (maximum size: 100 mb)\"}");
        assertNull(big.jobId);
        assertEquals("PS_BAD_REQUEST", big.error.errorCode);
        assertTrue(big.error.reason.contains("100 mb"));
    }

    @Test
    @DisplayName("파일 결과 — done 전엔 계속 기다리고, done 이면 metadata.action(log/block). no such jobId 는 오류")
    void filePoll() {
        PsResponseParser.FilePoll pending = PsResponseParser.parseFilePoll(200, "{\"status\":\"processing\"}");
        assertFalse(pending.done);

        PsResponseParser.FilePoll ok = PsResponseParser.parseFilePoll(200,
                "{\"status\":\"done\",\"content\":\"hello\\n\",\"metadata\":{\"action\":\"log\",\"violations\":[],\"findings\":{}}}");
        assertTrue(ok.done);
        assertEquals(PsVerdict.Kind.LOG, ok.verdict.kind);

        PsResponseParser.FilePoll blocked = PsResponseParser.parseFilePoll(200,
                "{\"status\":\"done\",\"content\":\"x\",\"metadata\":{\"action\":\"block\","
                + "\"violations\":[\"Regex\",\"Sensitive Data\"],\"findings\":{\"Regex\":[{\"entity\":\"SECRET\"}]}}}");
        assertEquals(PsVerdict.Kind.BLOCK, blocked.verdict.kind);
        assertEquals(java.util.List.of("Regex", "Sensitive Data"), blocked.verdict.violations);

        PsResponseParser.FilePoll noJob = PsResponseParser.parseFilePoll(400, "{\"reason\":\"no such jobId\"}");
        assertTrue(noJob.done);
        assertEquals("no such jobId", noJob.verdict.reason);

        assertTrue(PsResponseParser.parseFilePoll(200, "{\"status\":\"done\",\"metadata\":{}}").verdict.isError());
    }

    // ── 가이드 원본 샘플(선택) ─────────────────────────────────────

    @Test
    @EnabledIfSystemProperty(named = "ps.guide.samples", matches = ".+")
    @DisplayName("가이드 v1.7 원본 샘플 9종 — 각 절의 기대 판정과 같다 (-Dps.guide.samples)")
    void guideSamples() throws Exception {
        Path dir = Paths.get(System.getProperty("ps.guide.samples"));
        assertEquals(PsVerdict.Kind.LOG, protectOf(dir, "3.2.2.1", PsVerdict.Target.PROMPT).kind);
        PsVerdict m = protectOf(dir, "3.2.2.2", PsVerdict.Target.PROMPT);
        assertEquals(PsVerdict.Kind.MODIFY, m.kind);
        assertNotNull(m.modifiedText);
        assertEquals(PsVerdict.Kind.BLOCK, protectOf(dir, "3.2.2.3", PsVerdict.Target.PROMPT).kind);
        assertEquals(PsVerdict.Kind.LOG, protectOf(dir, "3.2.2.4", PsVerdict.Target.RESPONSE).kind);
        assertEquals(PsVerdict.Kind.MODIFY, protectOf(dir, "3.2.2.5", PsVerdict.Target.RESPONSE).kind);
        assertEquals(PsVerdict.Kind.BLOCK, protectOf(dir, "3.2.2.6", PsVerdict.Target.RESPONSE).kind);
        PsVerdict d = protectOf(dir, "3.2.2.7", PsVerdict.Target.PROMPT);
        assertEquals(PsVerdict.Kind.LOG, d.kind);
        assertTrue(d.monitorOnly);
        assertEquals(PsVerdict.Kind.LOG, PsResponseParser.parseFilePoll(200, read(dir, "4.3.2.1")).verdict.kind);
        assertEquals(PsVerdict.Kind.BLOCK, PsResponseParser.parseFilePoll(200, read(dir, "4.3.2.2")).verdict.kind);
    }

    private static PsVerdict protectOf(Path dir, String id, PsVerdict.Target t) throws Exception {
        return PsResponseParser.parseProtect(200, read(dir, id), t);
    }

    private static String read(Path dir, String id) throws Exception {
        return new String(Files.readAllBytes(dir.resolve("fx_" + id + ".json")), StandardCharsets.UTF_8);
    }
}
