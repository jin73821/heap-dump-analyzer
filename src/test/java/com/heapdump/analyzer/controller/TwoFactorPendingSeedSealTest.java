package com.heapdump.analyzer.controller;

import com.heapdump.analyzer.config.TwoFactorAuthenticationSuccessHandler;
import com.heapdump.analyzer.service.TwoFactorConfigService;
import com.heapdump.analyzer.service.TwoFactorService;
import com.heapdump.analyzer.util.AesEncryptor;
import com.heapdump.analyzer.util.TotpUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.ui.ExtendedModelMap;

import java.util.List;

import static com.heapdump.analyzer.controller.TwoFactorController.PENDING_SECRET_ATTR;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/**
 * OTP 등록 대기 seed 는 세션에 봉인해서 넣는다 (보안 조사 S5-007, 2026-12-21).
 *
 * <p>세션은 Spring Session JDBC 라 속성이 {@code SPRING_SESSION_ATTRIBUTES} 에 직렬화돼 저장된다. 등록 화면만 열고
 * 그만두면 대기 seed 가 세션이 끝날 때까지 DB 에 남는데, 확정된 seed({@code users.otp_secret})는 {@code ENC(…)} 인 반면
 * 대기 seed 만 평문이었다.
 */
class TwoFactorPendingSeedSealTest {

    private TwoFactorService twoFactorService;
    private TwoFactorController controller;
    private MockHttpSession session;
    private MockHttpServletRequest req;
    private final Authentication preAuth = new UsernamePasswordAuthenticationToken("otp-user", "n/a",
            List.of(new SimpleGrantedAuthority(TwoFactorAuthenticationSuccessHandler.ROLE_PRE_AUTH)));

    @BeforeEach
    void setUp() {
        TwoFactorConfigService config = Mockito.mock(TwoFactorConfigService.class);
        Mockito.when(config.isOtpMode()).thenReturn(true);
        twoFactorService = Mockito.mock(TwoFactorService.class);
        Mockito.when(twoFactorService.isEnrolled("otp-user")).thenReturn(false);
        Mockito.when(twoFactorService.completeAuthentication(any(), any()))
                .thenReturn(TwoFactorService.LoginCompletion.COMPLETE);
        controller = new TwoFactorController(config, twoFactorService);
        session = new MockHttpSession();
        req = new MockHttpServletRequest();
        req.setSession(session);
    }

    /** 등록 화면을 열고, 화면에 보인 수동 입력 코드(= seed)를 돌려준다. */
    private String openSetup(String renew) {
        ExtendedModelMap model = new ExtendedModelMap();
        String view = controller.setupPage(preAuth, req, new MockHttpServletResponse(), renew, null, model);
        assertEquals("login-otp-setup", view);
        return ((String) model.get("manualCode")).replace(" ", "");
    }

    private String stored() {
        return (String) session.getAttribute(PENDING_SECRET_ATTR);
    }

    @Test
    @DisplayName("세션에는 ENC(…) 만 들어가고 seed 평문은 없다")
    void pendingSeedIsSealedInSession() {
        String seed = openSetup(null);

        String raw = stored();
        assertTrue(raw.startsWith("ENC(") && raw.endsWith(")"), "봉인되지 않았다");
        assertFalse(raw.contains(seed), "seed 평문이 세션 값에 남았다");
        assertEquals(seed, TwoFactorController.unsealPending(raw));
    }

    @Test
    @DisplayName("화면을 다시 열어도 같은 seed — 봉인만 새로 한다(무작위 IV)")
    void reopeningKeepsSameSeed() {
        String first = openSetup(null);
        String firstRaw = stored();
        String second = openSetup(null);

        assertEquals(first, second, "다시 열 때 seed 가 바뀌면 이미 찍은 QR 이 무효가 된다");
        assertNotEquals(firstRaw, stored());
        assertNotEquals(first, openSetup("1"), "renew=1 은 새 seed");
    }

    @Test
    @DisplayName("확정은 봉인을 풀어 평문 seed 로 등록하고, 성공하면 세션에서 지운다")
    void confirmUnsealsAndClears() {
        String seed = openSetup(null);
        Mockito.when(twoFactorService.enroll(eq("otp-user"), anyString(), anyString()))
                .thenReturn(TwoFactorService.EnrollResult.SUCCESS);

        String view = controller.confirmSetup(preAuth, req, new MockHttpServletResponse(), "123456");

        ArgumentCaptor<String> seedArg = ArgumentCaptor.forClass(String.class);
        Mockito.verify(twoFactorService).enroll(eq("otp-user"), seedArg.capture(), eq("123456"));
        assertEquals(seed, seedArg.getValue());
        assertEquals("redirect:/", view);
        assertNull(session.getAttribute(PENDING_SECRET_ATTR));
    }

    @Test
    @DisplayName("코드가 틀리면 seed 는 봉인된 채 남는다(재입력)")
    void invalidCodeKeepsSealedSeed() {
        String seed = openSetup(null);
        Mockito.when(twoFactorService.enroll(eq("otp-user"), anyString(), anyString()))
                .thenReturn(TwoFactorService.EnrollResult.INVALID_CODE);

        assertEquals("redirect:/login/otp/setup?error=invalid",
                controller.confirmSetup(preAuth, req, new MockHttpServletResponse(), "000000"));
        assertEquals(seed, TwoFactorController.unsealPending(stored()));
    }

    @Test
    @DisplayName("배포 전 평문으로 넣은 대기 seed 는 받아서 봉인으로 바꾼다 — 등록 중이던 사용자가 QR 을 다시 찍지 않게")
    void legacyPlainSeedIsResealed() {
        String legacy = TotpUtil.generateSecretBase32();
        session.setAttribute(PENDING_SECRET_ATTR, legacy);

        assertEquals(legacy, openSetup(null));
        assertTrue(stored().startsWith("ENC("));
    }

    @Test
    @DisplayName("풀리지 않는 값은 버리고 새 seed 로 다시 시작한다")
    void brokenValueStartsOver() {
        session.setAttribute(PENDING_SECRET_ATTR, "ENC(v2deadbeef)");
        assertEquals("redirect:/login/otp/setup",
                controller.confirmSetup(preAuth, req, new MockHttpServletResponse(), "123456"));
        assertNull(session.getAttribute(PENDING_SECRET_ATTR), "깨진 값이 세션에 남았다");
        Mockito.verify(twoFactorService, Mockito.never()).enroll(anyString(), anyString(), anyString());

        String fresh = openSetup(null);
        assertEquals(fresh, TwoFactorController.unsealPending(stored()));
    }

    @Test
    @DisplayName("unsealPending — seed 형식이 아니면 평문·봉인 모두 거부")
    void unsealRejectsNonSeed() {
        assertNull(TwoFactorController.unsealPending(null));
        assertNull(TwoFactorController.unsealPending(42));
        assertNull(TwoFactorController.unsealPending(""));
        assertNull(TwoFactorController.unsealPending("hello world"));
        assertNull(TwoFactorController.unsealPending("ENC(" + AesEncryptor.encrypt("not a seed!") + ")"));
    }
}
