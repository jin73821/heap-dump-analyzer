package com.heapdump.analyzer.service;

import com.heapdump.analyzer.controller.AuthController;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.ui.ExtendedModelMap;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 계정 변경으로 끊긴 세션의 이유 안내 (2026-12-13, S2-002 후속).
 *
 * <p>고정하는 계약: ① 감사 사유 9종 → 코드 5종 ② 코드별 문구는 사용자가 정한 문구 그대로 ③ 기억은 7일, 꺼내도 지우지 않는다
 * ④ 상한을 넘으면 만료분을 치우고 그래도 차 있으면 기억하지 않는다 ⑤ 로그인 화면은 코드로 고정 문구만 고르고 모르는 코드는 무시한다
 * ⑥ 화면 스크립트가 401 본문의 ended 를 이동 주소로 넘긴다.
 */
class EndedSessionRegistryTest {

    @Test
    @DisplayName("감사 사유 → 코드: 관리자 조치 6종 + 본인 변경 3종, 그 밖은 null")
    void reasonToCode() {
        assertEquals("role", EndedSessionRegistry.codeFor("role-change"));
        assertEquals("disabled", EndedSessionRegistry.codeFor("disabled"));
        assertEquals("password", EndedSessionRegistry.codeFor("password-set"));
        assertEquals("password", EndedSessionRegistry.codeFor("password-reset-required"));
        assertEquals("password", EndedSessionRegistry.codeFor("own-password-change"));
        assertEquals("password", EndedSessionRegistry.codeFor("forced-password-change"));
        assertEquals("otp", EndedSessionRegistry.codeFor("otp-reset"));
        assertEquals("otp", EndedSessionRegistry.codeFor("own-otp-reset"));
        assertEquals("deleted", EndedSessionRegistry.codeFor("delete"));
        assertEquals("concurrent", EndedSessionRegistry.codeFor("concurrent-login"));
        assertEquals("concurrent", EndedSessionRegistry.codeFor(UserSessionService.REASON_CONCURRENT_LOGIN));
        assertNull(EndedSessionRegistry.codeFor("unknown"));
        assertNull(EndedSessionRegistry.codeFor(null));
    }

    @Test
    @DisplayName("코드별 문구는 사용자가 정한 문구 그대로, 모르는 코드는 null")
    void messages() {
        assertEquals("계정의 역할이 변경되었습니다. 재로그인 하세요.", EndedSessionRegistry.messageOf("role"));
        assertEquals("계정이 비활성화 되었습니다. 관리자에게 문의하세요.", EndedSessionRegistry.messageOf("disabled"));
        assertEquals("비밀번호가 수정/초기화 되었습니다. 재로그인 하세요.", EndedSessionRegistry.messageOf("password"));
        assertEquals("OTP 인증정보가 초기화 되었습니다. 재로그인 하세요.", EndedSessionRegistry.messageOf("otp"));
        assertEquals("계정이 삭제 되었습니다. 관리자에게 문의하세요.", EndedSessionRegistry.messageOf("deleted"));
        assertEquals("다른 곳에서 같은 계정으로 로그인하여 접속이 종료되었습니다. 본인이 아니면 비밀번호를 변경하세요.",
                EndedSessionRegistry.messageOf("concurrent"));
        assertNull(EndedSessionRegistry.messageOf("<script>"));
        assertNull(EndedSessionRegistry.messageOf(null));
    }

    @Test
    @DisplayName("기억은 7일 — 꺼내도 지우지 않고, 기간이 지나면 잊는다")
    void ttlAndNonConsuming() {
        AtomicLong now = new AtomicLong(1_000_000L);
        EndedSessionRegistry r = new EndedSessionRegistry(now::get);
        r.remember("s1", "role");

        assertEquals("role", r.codeOf("s1"));
        assertEquals("role", r.codeOf("s1"), "같은 쿠키로 동시에 오는 요청도 같은 이유를 받는다");

        now.addAndGet(EndedSessionRegistry.TTL_MS);
        assertNull(r.codeOf("s1"));
        assertEquals(0, r.size(), "만료분은 꺼낼 때 치운다");
    }

    @Test
    @DisplayName("빈 ID·모르는 코드는 기억하지 않는다")
    void ignoresInvalid() {
        EndedSessionRegistry r = new EndedSessionRegistry();
        r.remember(null, "role");
        r.remember("", "role");
        r.remember("s1", "nope");
        r.remember("s2", null);
        assertEquals(0, r.size());
        assertNull(r.codeOf(null));
    }

    @Test
    @DisplayName("상한: 만료분을 치워 자리를 만들고, 그래도 차 있으면 기억하지 않는다")
    void cap() {
        AtomicLong now = new AtomicLong(0L);
        EndedSessionRegistry r = new EndedSessionRegistry(now::get);
        for (int i = 0; i < EndedSessionRegistry.MAX_ENTRIES; i++) r.remember("old-" + i, "role");

        r.remember("full", "otp");
        assertNull(r.codeOf("full"), "가득 차 있고 만료분이 없으면 기억하지 않는다");

        now.addAndGet(EndedSessionRegistry.TTL_MS);
        r.remember("fresh", "otp");
        assertEquals("otp", r.codeOf("fresh"));
        assertEquals(1, r.size());
    }

    @Test
    @DisplayName("로그인 화면: ?ended=코드 면 그 문구, 모르는 코드는 무시, 일반 만료와 같이 오면 이유가 우선")
    void loginPage() {
        AuthController c = new AuthController(Mockito.mock(TwoFactorConfigService.class));

        ExtendedModelMap m = new ExtendedModelMap();
        c.loginPage(null, null, null, "role", null, m);
        assertEquals("계정의 역할이 변경되었습니다. 재로그인 하세요.", m.get("expiredMessage"));

        ExtendedModelMap both = new ExtendedModelMap();
        c.loginPage(null, null, "true", "deleted", null, both);
        assertEquals("계정이 삭제 되었습니다. 관리자에게 문의하세요.", both.get("expiredMessage"));

        ExtendedModelMap forged = new ExtendedModelMap();
        c.loginPage(null, null, null, "<b>hi</b>", null, forged);
        assertNull(forged.get("expiredMessage"), "주소창에 넣은 임의 값은 화면에 나오지 않는다");
    }

    @Test
    @DisplayName("화면 스크립트: 401 본문의 ended 를 /login?ended= 로 넘기고, 다른 탭·주소 정리도 같이 한다")
    void clientWiring() throws IOException {
        String st = read("src/main/resources/static/js/session-timeout.js");
        assertTrue(st.contains("ENDED_URL_PREFIX  = '/login?ended='"), "이동 주소");
        assertTrue(st.contains("ENDED_CODE_RE     = /^[a-z]{1,16}$/"), "코드만 주소에 싣는다");
        assertTrue(st.contains("ST.notifyExpired = function (source, endedCode)"), "진입점이 코드를 받는다");
        assertTrue(st.contains("post('expired', { reason: reason, endedCode: _endedCode })"), "다른 탭에도 이유를 넘긴다");
        assertTrue(st.contains("noteEndedCode(s.endedCode)") && st.contains("noteEndedCode(d.endedCode)"), "BC·공유 상태 양쪽에서 받는다");
        assertTrue(st.contains("ST.notifyExpired('keepalive', ST.endedCodeOf(t))"), "keep-alive 도 이유를 넘긴다");

        String banner = read("src/main/resources/templates/fragments/banner.html");
        assertTrue(banner.contains("notifyExpired('banner-poll',") && banner.contains("endedCodeOf(t)"), "배너 폴링");

        String live = read("src/main/resources/static/js/live-refresh.js");
        assertTrue(live.contains("notifyExpired('live-refresh', ST.endedCodeOf ? ST.endedCodeOf(t) : null)"), "부분 갱신 폴링");

        String common = read("src/main/resources/static/js/common.js");
        assertTrue(common.contains("endedMsg || '로그인 세션이 만료되었습니다. 다시 로그인해 주세요.'"), "버튼 오류 문구도 이유로");

        String login = read("src/main/resources/templates/login.html");
        assertTrue(login.contains("location.search.indexOf('ended') >= 0"), "새로고침해도 문구가 남지 않게 주소를 정리한다(함정 3)");
    }

    private static String read(String p) throws IOException {
        return Files.readString(Path.of(p), StandardCharsets.UTF_8);
    }
}
