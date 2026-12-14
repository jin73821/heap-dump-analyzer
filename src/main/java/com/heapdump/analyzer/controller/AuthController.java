package com.heapdump.analyzer.controller;

import com.heapdump.analyzer.service.TwoFactorConfigService;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

@Controller
public class AuthController {

    static final String EXPIRED_ON_SUBMIT_MESSAGE = "세션이 만료됐습니다. 다시 입력해 주세요.";

    private final TwoFactorConfigService twoFactorConfig;

    public AuthController(TwoFactorConfigService twoFactorConfig) {
        this.twoFactorConfig = twoFactorConfig;
    }

    @GetMapping("/login")
    public String loginPage(@RequestParam(value = "error", required = false) String error,
                            @RequestParam(value = "logout", required = false) String logout,
                            @RequestParam(value = "expired", required = false) String expired,
                            @RequestParam(value = "ended", required = false) String ended,
                            @RequestParam(value = "ssoNotice", required = false) String ssoNotice,
                            Model model) {
        if ("disabled".equals(error)) {
            model.addAttribute("disabledMessage", "비활성화된 계정입니다. 관리자에게 문의하세요.");
        } else if ("locked".equals(error)) {
            model.addAttribute("disabledMessage", "계정이 잠겼습니다 (반복 인증 실패). 관리자에게 잠금 해제를 문의하세요.");
        } else if ("unavailable".equals(error)) {
            // 사용자 조회 실패(InternalAuthenticationServiceException — DB 연결 불가 등). 자격 증명 오류와 분리한다
            model.addAttribute("unavailableMessage", "데이터베이스에 연결할 수 없어 로그인할 수 없습니다.\n잠시 후 다시 시도해 주세요.");
        } else if ("expired".equals(error)) {
            // 로그인 화면을 세션 유효 시간보다 오래 열어 두고 제출 → CSRF 토큰 소실(SecurityConfig.onAccessDenied, 함정 99).
            // 자격 증명 오류가 아니다. (?expired 는 무동작 자동 로그아웃 — 다른 경우라 문구도 다르다)
            model.addAttribute("expiredMessage", EXPIRED_ON_SUBMIT_MESSAGE);
        } else if (error != null) {
            model.addAttribute("errorMessage", "아이디 또는 비밀번호가 올바르지 않습니다.");
        }
        if (logout != null) {
            model.addAttribute("logoutMessage", "로그아웃 되었습니다.");
        }
        if (expired != null) {
            model.addAttribute("expiredMessage", "세션이 만료되어 자동으로 로그아웃 되었습니다.\n다시 로그인해 주세요.");
        }
        // 관리자 조치·본인 변경으로 끊긴 세션(S2-002 후속) — 코드로 고정 문구만 고른다. 모르는 코드는 무시(주소창 조작 방어).
        // 다른 탭이 일반 만료(?expired)로 함께 와도 이유가 있으면 이유를 보인다
        String endedMessage = com.heapdump.analyzer.service.EndedSessionRegistry.messageOf(ended);
        if (endedMessage != null) {
            if (com.heapdump.analyzer.service.EndedSessionRegistry.CONCURRENT.equals(ended)) {
                // 동시 로그인으로 밀려난 세션은 모달로 알린다(2026-12-14 사용자 지시). 다른 탭이 함께 보낸
                // 일반 만료 문구(?expired)가 카드에 겹쳐 나오지 않게 지운다
                model.asMap().remove("expiredMessage");
                model.addAttribute("endedModalMessage", endedMessage);
            } else {
                model.addAttribute("expiredMessage", endedMessage);
            }
        }
        if (ssoNotice != null) {
            model.addAttribute("logoutMessage", "SSO 연동은 사내 가이드 확인 후 제공 예정입니다. ID/PW 로그인을 이용해 주세요.");
        }
        // mode=sso 일 때만 로그인 화면에 SSO 로그인 버튼 표시 (off/otp 는 기존 화면 그대로)
        model.addAttribute("twoFactorMode", twoFactorConfig.getTwoFactorMode());
        return "login";
    }
}
