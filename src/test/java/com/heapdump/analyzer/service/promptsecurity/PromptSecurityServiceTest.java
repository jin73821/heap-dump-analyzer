package com.heapdump.analyzer.service.promptsecurity;

import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.model.entity.LlmGuardLog;
import com.heapdump.analyzer.service.llmguard.LlmGuardLogService;
import com.heapdump.analyzer.util.LlmGuardContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * PromptSecurityService — 가짜 PS(JDK HttpServer)로 실제 HTTP 를 돌린다.
 * 판정 적용(Protect/Detect·장애 정책)·첨부 파일 흐름·채팅 입력 검사 표지·기록(원문 없음)·설정 영속화.
 */
class PromptSecurityServiceTest {

    private FakePromptSecurity fake;
    private LlmGuardLogService logService;
    private PromptSecurityService ps;

    @BeforeEach
    void setUp() throws Exception {
        fake = new FakePromptSecurity();
        logService = Mockito.mock(LlmGuardLogService.class);
        ps = new PromptSecurityService(new HeapDumpConfig(), logService);
        ps.filePollIntervalMs = 20;
        ps.apply(settings(PsMode.PROTECT, true));
    }

    @AfterEach
    void tearDown() {
        ps.shutdown();
        fake.close();
        RequestContextHolder.resetRequestAttributes();
        LlmGuardContext.clear();
    }

    private PromptSecurityService.Settings settings(PsMode mode, boolean failOpen) {
        PromptSecurityService.Settings s = new PromptSecurityService.Settings();
        s.enabled = true;
        ReflectionTestUtils.setField(ps, "mode", mode);   // properties 전용이라 설정 묶음에 없다
        s.protectUrl = fake.protectUrl();
        s.fileUrl = fake.fileUrl();
        s.appId = "test-app-id-0001";
        s.failOpen = failOpen;
        s.connectTimeoutSeconds = 2;
        s.readTimeoutSeconds = 2;
        s.fileMaxWaitSeconds = 10;
        return s;
    }

    @SuppressWarnings("unchecked")
    private List<LlmGuardLog> written(int times) {
        ArgumentCaptor<List<LlmGuardLog>> cap = ArgumentCaptor.forClass(List.class);
        Mockito.verify(logService, Mockito.timeout(3000).times(times)).write(cap.capture());
        List<LlmGuardLog> all = new ArrayList<>();
        for (List<LlmGuardLog> l : cap.getAllValues()) all.addAll(l);
        return all;
    }

    // ── 요청 형식 ───────────────────────────────────────────────

    @Test
    @DisplayName("APP-ID 헤더·prompt/response 필드·user 를 보낸다")
    void requestShape() {
        ps.screenPrompt("alice", "안녕하세요");
        ps.screenResponse("alice", "응답입니다");
        assertEquals(2, fake.calls.size());
        FakePromptSecurity.Call p = fake.calls.get(0);
        assertEquals("test-app-id-0001", p.appId);
        assertEquals("prompt", p.field);
        assertEquals("안녕하세요", p.text);
        assertEquals("alice", p.user);
        assertEquals("response", fake.calls.get(1).field);
        ps.screenPrompt(null, "x");
        assertEquals("system", fake.calls.get(2).user, "사용자 없는 배경 호출은 system");
    }

    @Test
    @DisplayName("비활성(꺼짐·APP-ID 없음·토글 OFF)이면 호출하지 않고 통과")
    void inactive() {
        PromptSecurityService.Settings s = settings(PsMode.PROTECT, true);
        s.checkPrompt = false;
        ps.apply(s);
        assertSame(PsVerdict.Outcome.PASS, ps.screenPrompt("a", "text").outcome);
        assertEquals(0, fake.calls.size());

        s = settings(PsMode.PROTECT, true);
        s.enabled = false;
        ps.apply(s);
        assertFalse(ps.isActive());
        ps.screenResponse("a", "text");

        PromptSecurityService noId = new PromptSecurityService(new HeapDumpConfig(), logService);
        PromptSecurityService.Settings s2 = settings(PsMode.PROTECT, true);
        s2.appId = null;
        noId.apply(s2);
        assertTrue(noId.isEnabled());
        assertFalse(noId.isActive(), "APP-ID 가 없으면 켜져 있어도 동작하지 않는다(자체 LLM Guard 가 계속 돈다)");
        noId.screenPrompt("a", "text");
        noId.shutdown();
        assertEquals(0, fake.calls.size());
    }

    // ── Protect ────────────────────────────────────────────────

    @Test
    @DisplayName("Protect — modify 는 가린 문구, block 은 거부, log 는 원문. 기록에는 원문이 없다")
    void protectActions() {
        fake.protect = c -> c.text.contains("여권")
                ? FakePromptSecurity.modify(c, "여권번호 [REDACTED_1]")
                : c.text.contains("010-") ? FakePromptSecurity.block(c) : FakePromptSecurity.log(c);

        PromptSecurityService.Decision m = ps.screenPrompt("bob", "여권번호 M00000000 확인");
        assertTrue(m.modified());
        assertEquals("여권번호 [REDACTED_1]", m.text);

        PromptSecurityService.Decision b = ps.screenPrompt("bob", "연락처 010-0000-0000");
        assertTrue(b.denied());
        assertEquals(PromptSecurityService.CODE_BLOCKED, b.code);
        assertTrue(b.message.contains("보안 정책"));

        PromptSecurityService.Decision rb = ps.screenResponse("bob", "카드 010-");
        assertEquals(PromptSecurityService.MSG_RESPONSE_BLOCKED, rb.message);

        PromptSecurityService.Decision ok = ps.screenPrompt("bob", "힙 덤프 질문");
        assertEquals(PsVerdict.Outcome.PASS, ok.outcome);
        assertEquals("힙 덤프 질문", ok.text);

        List<LlmGuardLog> rows = written(3);   // modify · block · response block (log 는 기록하지 않는다)
        assertEquals(LlmGuardLog.ACT_PS_MODIFIED, rows.get(0).getAction());
        assertEquals(LlmGuardLog.ACT_PS_BLOCKED, rows.get(1).getAction());
        assertEquals(LlmGuardLog.DIR_OUTPUT, rows.get(2).getDirection());
        for (LlmGuardLog r : rows) {
            assertEquals(LlmGuardLog.CATEGORY_PS, r.getCategory());
            assertTrue(r.getRuleName().startsWith("Prompt Security"));
            assertNull(r.getRuleId());
            assertFalse(r.getSample().contains("M00000000") || r.getSample().contains("010-0000"), "원문이 기록됐다: " + r.getSample());
            assertTrue(r.getSample().contains("id=prid-"), r.getSample());
            assertEquals("bob", r.getUsername());
        }
    }

    @Test
    @DisplayName("장애 — 401·시간 초과·연결 실패: failOpen 이면 통과+PS_ERROR 기록, 아니면 PROMPT_SECURITY_ERROR 거부")
    void failures() {
        fake.protect = c -> FakePromptSecurity.error(401, "Token Verification Error");
        PromptSecurityService.Decision open = ps.screenPrompt("a", "x");
        assertEquals(PsVerdict.Outcome.PASS, open.outcome);
        assertEquals("x", open.text);
        assertEquals("PS_AUTH", open.verdict.errorCode);

        ps.apply(settings(PsMode.PROTECT, false));
        PromptSecurityService.Decision closed = ps.screenPrompt("a", "x");
        assertTrue(closed.denied());
        assertEquals(PromptSecurityService.CODE_ERROR, closed.code);

        PromptSecurityService.Settings s = settings(PsMode.PROTECT, false);
        s.readTimeoutSeconds = 1;
        ps.apply(s);
        fake.protect = c -> FakePromptSecurity.log(c).delayed(1800);
        PromptSecurityService.Decision slow = ps.screenPrompt("a", "x");
        assertTrue(slow.denied());
        assertEquals("PS_TIMEOUT", slow.verdict.errorCode);

        PromptSecurityService.Settings down = settings(PsMode.PROTECT, true);
        down.protectUrl = "http://127.0.0.1:1/api/protect";
        ps.apply(down);
        PromptSecurityService.Decision conn = ps.screenPrompt("a", "x");
        assertEquals(PsVerdict.Outcome.PASS, conn.outcome);
        assertEquals("PS_CONNECT", conn.verdict.errorCode);

        List<LlmGuardLog> rows = written(4);
        assertTrue(rows.stream().allMatch(r -> LlmGuardLog.ACT_PS_ERROR.equals(r.getAction())));
        assertTrue(rows.get(1).getSample().contains("fail-closed"), rows.get(1).getSample());
    }

    // ── Detect ────────────────────────────────────────────────

    @Test
    @DisplayName("Detect — 기다리지 않고 원문 통과, 검사·기록은 비동기(block 도 PS_DETECTED)")
    void detectAsync() {
        ps.apply(settings(PsMode.DETECT, false));
        fake.protect = c -> FakePromptSecurity.block(c).delayed(300);
        long t0 = System.currentTimeMillis();
        PromptSecurityService.Decision d = ps.screenPrompt("carol", "비밀 문구");
        assertTrue(System.currentTimeMillis() - t0 < 250, "Detect 가 PS 응답을 기다렸다");
        assertEquals(PsVerdict.Outcome.PASS, d.outcome);
        assertEquals("비밀 문구", d.text);
        List<LlmGuardLog> rows = written(1);
        assertEquals(LlmGuardLog.ACT_PS_DETECTED, rows.get(0).getAction());
        assertTrue(rows.get(0).getSample().contains("Detect"));
        assertEquals("carol", rows.get(0).getUsername());
    }

    @Test
    @DisplayName("detectResponse — Protect 설정이어도 적용하지 않고 비동기 기록만")
    void detectResponseNeverApplies() {
        fake.protect = c -> FakePromptSecurity.block(c);
        ps.detectResponse("dave", "이미 흘려보낸 응답");
        List<LlmGuardLog> rows = written(1);
        assertEquals(LlmGuardLog.ACT_PS_DETECTED, rows.get(0).getAction());
        assertEquals("response", fake.calls.get(0).field);
    }

    // ── 첨부 파일 ─────────────────────────────────────────────

    @Test
    @DisplayName("파일 — 업로드 → 대기 2회 → done(log). 같은 파일은 10분 안에 다시 올리지 않는다")
    void fileFlow() {
        fake.fileResults.add(FakePromptSecurity.filePending());
        fake.fileResults.add(FakePromptSecurity.filePending());
        byte[] data = "hello world".getBytes(StandardCharsets.UTF_8);
        PromptSecurityService.Decision d = ps.screenFile("e", "../로그 \"a\".txt", "text/plain", data);
        assertEquals(PsVerdict.Outcome.PASS, d.outcome);
        assertEquals(1, fake.uploads.size());
        assertEquals(3, fake.polls.get());
        String raw = fake.uploads.get(0);
        assertTrue(raw.contains("name=\"file\"; filename=\"____a_.txt\""), "파일명이 헤더를 깨면 안 된다: " + raw);
        assertTrue(raw.contains("Content-Type: text/plain"));
        assertFalse(raw.contains("policy_name"), "정책 이름이 비면 보내지 않는다");

        ps.screenFile("e", "다른이름.txt", "text/plain", data);
        assertEquals(1, fake.uploads.size(), "통과한 같은 내용은 캐시로 건너뛴다");
    }

    @Test
    @DisplayName("파일 — block 이면 거부, no such jobId·최대 대기 초과는 장애 정책")
    void fileBlockAndErrors() {
        PromptSecurityService.Settings s = settings(PsMode.PROTECT, false);
        s.filePolicyName = "file-policy-a";
        ps.apply(s);
        fake.fileDefault = FakePromptSecurity.fileDone("block");
        PromptSecurityService.Decision b = ps.screenFile("e", "a.log", "text/plain", "1".getBytes(StandardCharsets.UTF_8));
        assertTrue(b.denied());
        assertTrue(b.message.contains("a.log"));
        assertTrue(fake.uploads.get(0).contains("name=\"policy_name\"\r\n\r\nfile-policy-a"));

        fake.fileDefault = FakePromptSecurity.error(400, "no such jobId");
        PromptSecurityService.Decision nj = ps.screenFile("e", "b.log", "text/plain", "2".getBytes(StandardCharsets.UTF_8));
        assertTrue(nj.denied());
        assertEquals(PromptSecurityService.CODE_ERROR, nj.code);

        fake.fileDefault = FakePromptSecurity.filePending();
        ReflectionTestUtils.setField(ps, "fileMaxWaitSeconds", 1);
        long t0 = System.currentTimeMillis();
        PromptSecurityService.Decision to = ps.screenFile("e", "c.log", "text/plain", "3".getBytes(StandardCharsets.UTF_8));
        assertEquals("PS_FILE_TIMEOUT", to.verdict.errorCode);
        assertTrue(System.currentTimeMillis() - t0 < 3000);

        fake.upload = raw -> FakePromptSecurity.error(400, "error handling file (maximum size: 100 mb)");
        PromptSecurityService.Decision big = ps.screenFile("e", "d.log", "text/plain", "4".getBytes(StandardCharsets.UTF_8));
        assertEquals("PS_BAD_REQUEST", big.verdict.errorCode);
    }

    // ── 채팅 입력 ─────────────────────────────────────────────

    private static List<Map<String, String>> chat(String... userTexts) {
        List<Map<String, String>> l = new ArrayList<>();
        for (String t : userTexts) {
            Map<String, String> u = new LinkedHashMap<>();
            u.put("role", "user");
            u.put("content", t);
            l.add(u);
            Map<String, String> a = new LinkedHashMap<>();
            a.put("role", "assistant");
            a.put("content", "답");
            l.add(a);
        }
        l.remove(l.size() - 1);
        return l;
    }

    @Test
    @DisplayName("채팅 입력 — 첨부 → 마지막 user 순으로 검사, modify 는 사본에 반영하고 같은 요청에 '검사함' 표지를 남긴다")
    void chatScreenMarksRequest() {
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest("POST", "/api/llm/chat")));
        fake.protect = c -> FakePromptSecurity.modify(c, "가린 질문");
        List<Map<String, String>> msgs = chat("첫 질문", "주민번호 포함 질문");
        Map<String, Object> att = new LinkedHashMap<>();
        att.put("name", "a.txt");
        att.put("mediaType", "text/plain");
        att.put("data", Base64.getEncoder().encodeToString("첨부".getBytes(StandardCharsets.UTF_8)));

        PromptSecurityService.ChatScreen cs = ps.screenChatInput("f", msgs, List.of(att));
        assertTrue(cs.allowed);
        assertEquals(1, fake.uploads.size());
        assertEquals(1, fake.promptCalls().size(), "마지막 user 1건만 검사한다");
        assertEquals("주민번호 포함 질문", fake.promptCalls().get(0).text);
        assertEquals("가린 질문", cs.messages.get(2).get("content"));
        assertEquals("주민번호 포함 질문", msgs.get(2).get("content"), "원본 목록을 바꾸면 안 된다");
        assertEquals("가린 질문", cs.modifiedPrompt);
        assertEquals(Boolean.TRUE, cs.signal().get("promptModified"));
        assertTrue(LlmGuardContext.isPromptScreened("가린 질문"));
        assertFalse(LlmGuardContext.isPromptScreened("주민번호 포함 질문"), "표지는 실제로 보낼(가린) 문구에만 맞는다");

        // 표지는 요청 범위 — 다음 요청(같은 스레드)으로 새지 않는다
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest("POST", "/api/llm/chat")));
        assertFalse(LlmGuardContext.isPromptScreened("가린 질문"));

        // 스트림 스레드로는 스냅샷이 실어 간다
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest("POST", "/api/llm/chat")));
        LlmGuardContext.markPromptScreened("q");
        LlmGuardContext.Snapshot snap = LlmGuardContext.capture();
        RequestContextHolder.resetRequestAttributes();
        assertFalse(LlmGuardContext.isPromptScreened("q"));
        LlmGuardContext.bind(snap);
        assertTrue(LlmGuardContext.isPromptScreened("q"));
        LlmGuardContext.clear();
        assertFalse(LlmGuardContext.isPromptScreened("q"));
    }

    @Test
    @DisplayName("채팅 입력 — 첨부가 막히면 프롬프트 검사 전에 거부, 프롬프트 block 은 거부(표지 없음)")
    void chatScreenDeny() {
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
        fake.fileDefault = FakePromptSecurity.fileDone("block");
        Map<String, Object> att = new LinkedHashMap<>();
        att.put("name", "x.png");
        att.put("mediaType", "image/png");
        att.put("data", Base64.getEncoder().encodeToString(new byte[]{1, 2, 3}));
        PromptSecurityService.ChatScreen f = ps.screenChatInput("g", chat("질문"), List.of(att));
        assertFalse(f.allowed);
        assertEquals(PromptSecurityService.CODE_BLOCKED, f.code);
        assertEquals(0, fake.promptCalls().size());

        fake.protect = FakePromptSecurity::block;
        PromptSecurityService.ChatScreen p = ps.screenChatInput("g", chat("질문"), null);
        assertFalse(p.allowed);
        assertFalse(LlmGuardContext.isPromptScreened("질문"));
    }

    // ── 분석 결과(JSON) ───────────────────────────────────────

    @Test
    @DisplayName("응답 JSON — modify 를 다시 파싱하고, 파싱이 안 되면 표시하지 않는다")
    void responseJson() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("summary", "담당자 연락처 포함");
        data.put("severity", "High");
        fake.protect = c -> FakePromptSecurity.modify(c, c.text.replace("담당자 연락처 포함", "[REDACTED]"));
        PromptSecurityService.Decision d = ps.screenResponseJson("h", data);
        assertTrue(d.modified());
        assertEquals("[REDACTED]", ((Map<?, ?>) d.parsed).get("summary"));
        assertEquals("High", ((Map<?, ?>) d.parsed).get("severity"));

        fake.protect = c -> FakePromptSecurity.modify(c, "{\"summary\": [REDACTED");
        PromptSecurityService.Decision bad = ps.screenResponseJson("h", data);
        assertTrue(bad.denied(), "가린 결과를 복원하지 못하면 fail-closed");
    }

    // ── 연결 시험 ─────────────────────────────────────────────

    @Test
    @DisplayName("연결 시험 — 저장 전 폼 값으로 호출, 기록하지 않음, Protect+monitor_only 면 경고")
    void testConnection() {
        fake.protect = c -> FakePromptSecurity.detectLog();
        PromptSecurityService.Settings form = settings(PsMode.PROTECT, true);
        form.appId = "form-app-id";
        Map<String, Object> r = ps.testConnection(form, null, "admin");
        assertEquals(true, r.get("success"));
        assertEquals("log", r.get("action"));
        assertEquals(true, r.get("monitorOnly"));
        assertNotNull(r.get("warning"));
        assertEquals("form-app-id", fake.calls.get(0).appId, "폼의 APP-ID 로 시험한다");
        assertEquals("Prompt Security connection test", fake.calls.get(0).text);

        form.appId = null;
        ps.testConnection(form, "x", "admin");
        assertEquals("test-app-id-0001", fake.calls.get(1).appId, "칸이 비면 저장된 APP-ID");

        fake.protect = c -> FakePromptSecurity.error(401, "Token Verification Error");
        Map<String, Object> e = ps.testConnection(form, "x", "admin");
        assertEquals(false, e.get("success"));
        assertEquals("PS_AUTH", e.get("errorCode"));
        assertEquals("Token Verification Error", e.get("error"));
        Mockito.verify(logService, Mockito.never()).write(Mockito.anyList());
    }

    // ── 설정 영속화 (함정 40) ─────────────────────────────────

    @Test
    @DisplayName("collectSettings → applyFromSettings 왕복, 두 훅의 항목 수 일치, APP-ID 는 ENC(...) 로만 저장")
    void persistence() {
        PromptSecurityService.Settings s = settings(PsMode.PROTECT, false);
        s.checkFile = false;
        s.filePolicyName = "pol";
        s.sslVerify = false;
        s.connectTimeoutSeconds = 4;
        s.readTimeoutSeconds = 11;
        s.fileMaxWaitSeconds = 90;
        ps.apply(s);

        Map<String, Object> saved = new LinkedHashMap<>();
        Map<String, String> props = new LinkedHashMap<>();
        ps.collectSettings(saved);
        ps.collectApplicationProperties(props);
        assertEquals(saved.size(), props.size(), "두 훅의 항목 수가 다르다");
        assertFalse(saved.containsKey("promptSecurityMode"), "모드를 settings.json 에 저장하면 안 된다");
        assertFalse(props.containsKey("prompt-security.mode"), "파일에서 고친 모드를 덮어쓰면 안 된다");
        assertTrue(props.keySet().stream().allMatch(k -> k.startsWith("prompt-security.")));
        String storedId = (String) saved.get("promptSecurityAppId");
        assertTrue(storedId.startsWith("ENC(") && !storedId.contains("test-app-id"), "APP-ID 가 평문으로 저장됐다");
        assertTrue(props.get("prompt-security.app-id").startsWith("ENC("));

        // 모든 설정 필드가 저장된다(appIdUnsealed 는 상태·mode 는 properties 전용이라 제외, appId 는 SecretValue)
        int settingsFields = 0;
        for (Field f : PromptSecurityService.class.getDeclaredFields()) {
            if (Modifier.isVolatile(f.getModifiers()) && !f.getName().equals("appIdUnsealed")
                    && !f.getName().equals("mode")) settingsFields++;
        }
        assertEquals(settingsFields + 1, saved.size(), "volatile 설정 필드 + appId 수와 저장 항목 수가 다르다");

        PromptSecurityService dst = new PromptSecurityService(new HeapDumpConfig(), logService);
        dst.applyFromSettings(saved);
        assertTrue(dst.isActive());
        assertFalse(dst.isFailOpen());
        assertFalse(dst.isCheckFile());
        assertEquals("pol", dst.getFilePolicyName());
        assertFalse(dst.isSslVerify());
        assertEquals(4, dst.getConnectTimeoutSeconds());
        assertEquals(11, dst.getReadTimeoutSeconds());
        assertEquals(90, dst.getFileMaxWaitSeconds());
        assertEquals(fake.protectUrl(), dst.getProtectUrl());
        assertFalse(dst.isAppIdUnsealed());
        assertTrue(dst.getAppIdMasked().startsWith("****"));
        assertFalse(dst.getAppIdMasked().contains("test-app"));
        dst.shutdown();

        // 평문으로 저장돼 있으면 재봉인 대상
        PromptSecurityService plain = new PromptSecurityService(new HeapDumpConfig(), logService);
        Map<String, Object> legacy = new LinkedHashMap<>();
        legacy.put("promptSecurityAppId", "plain-app-id");
        plain.applyFromSettings(legacy);
        assertTrue(plain.isAppIdUnsealed());
        Map<String, Object> resealed = new LinkedHashMap<>();
        plain.collectSettings(resealed);
        assertTrue(((String) resealed.get("promptSecurityAppId")).startsWith("ENC("));
        assertFalse(plain.isAppIdUnsealed());
        plain.shutdown();

        // 저장값이 없으면 기존 값 유지
        PromptSecurityService keep = new PromptSecurityService(new HeapDumpConfig(), logService);
        keep.applyFromSettings(new LinkedHashMap<>());
        assertEquals(PsMode.DETECT, keep.getMode());
        assertTrue(keep.isFailOpen());
        keep.shutdown();
    }

    @Test
    @DisplayName("모드는 properties 로만 정한다 — 예전 settings.json 값은 무시, 오타는 DETECT")
    void modeComesFromPropertiesOnly() {
        HeapDumpConfig cfg = new HeapDumpConfig();
        ReflectionTestUtils.setField(cfg, "promptSecurityMode", "protect");
        PromptSecurityService p = new PromptSecurityService(cfg, logService);
        p.init();
        assertEquals(PsMode.PROTECT, p.getMode());
        Map<String, Object> legacy = new LinkedHashMap<>();
        legacy.put("promptSecurityMode", "DETECT");
        p.applyFromSettings(legacy);
        assertEquals(PsMode.PROTECT, p.getMode(), "settings.json 이 properties 를 덮었다");
        p.apply(settings(PsMode.PROTECT, true));
        assertEquals(PsMode.PROTECT, p.getMode(), "화면 저장이 모드를 바꿨다");

        ReflectionTestUtils.setField(cfg, "promptSecurityMode", "PROTCT");
        p.init();
        assertEquals(PsMode.DETECT, p.getMode());
        assertFalse(PsMode.isKnown("PROTCT"));
        assertTrue(PsMode.isKnown(" detect ") && PsMode.isKnown(""));
        p.shutdown();
    }

    @Test
    @DisplayName("검증 — URL·시간 초과·파일 대기(가이드 3분 상한)·APP-ID 형식")
    void validation() {
        PromptSecurityService.Settings s = settings(PsMode.PROTECT, true);
        assertNull(PromptSecurityService.validate(s));
        s.protectUrl = "ftp://x/api";
        assertNotNull(PromptSecurityService.validate(s));
        s = settings(PsMode.PROTECT, true);
        s.fileMaxWaitSeconds = 181;
        assertNotNull(PromptSecurityService.validate(s));
        s = settings(PsMode.PROTECT, true);
        s.readTimeoutSeconds = 0;
        assertNotNull(PromptSecurityService.validate(s));
        s = settings(PsMode.PROTECT, true);
        s.appId = "a b";
        assertNotNull(PromptSecurityService.validate(s));
        s = settings(PsMode.PROTECT, true);
        s.filePolicyName = "a\nb";
        assertNotNull(PromptSecurityService.validate(s));
        PromptSecurityService.Settings bad = settings(PsMode.PROTECT, true);
        bad.protectUrl = "";
        assertThrows(IllegalArgumentException.class, () -> ps.apply(bad));
    }

    @Test
    @DisplayName("채팅 입력 — 풀 수 없는 첨부는 건너뛰지 않고 거부한다(줄바꿈 든 base64 포함, 두 모드 모두, S8-009)")
    void undecodableAttachmentDenied() {
        String wrapped = Base64.getMimeEncoder(4, "\n".getBytes(StandardCharsets.UTF_8)).encodeToString(new byte[]{1, 2, 3, 4, 5, 6});
        for (PsMode mode : PsMode.values()) {
            ps.apply(settings(mode, true));
            for (Object data : new Object[]{wrapped, "%%%", 7, null}) {
                Map<String, Object> att = new java.util.HashMap<>(Map.of("name", "a.png", "mediaType", "image/png"));
                att.put("data", data);
                PromptSecurityService.ChatScreen s = ps.screenChatInput("alice", chat("q"), List.of(att));
                assertFalse(s.allowed, mode + " " + data);
                assertEquals("FILE_INVALID", s.code);
            }
        }
        assertTrue(fake.calls.isEmpty(), "거부한 요청의 프롬프트까지 검사로 나갔다");
    }
}
