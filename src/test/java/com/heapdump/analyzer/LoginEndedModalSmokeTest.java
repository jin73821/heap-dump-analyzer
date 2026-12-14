package com.heapdump.analyzer;

import com.heapdump.analyzer.controller.AuthController;
import com.heapdump.analyzer.service.EndedSessionRegistry;
import com.heapdump.analyzer.service.TwoFactorConfigService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.ui.ExtendedModelMap;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 동시 로그인으로 끊긴 사용자 안내를 로그인 화면 모달로 보인다 (2026-12-14, 사용자 지시).
 *
 * <p>끊긴 브라우저는 배너 폴링·keep-alive·부분 갱신(401 본문 ended)이든 화면 이동(진입점 리다이렉트)이든
 * 모두 {@code /login?ended=concurrent} 로 온다. 그래서 모달은 로그인 화면 한 곳에만 둔다.
 * 다른 이유 코드(역할 변경 등 5종)는 종전대로 카드 안 문구다.
 */
class LoginEndedModalSmokeTest {

    private static final String MSG = EndedSessionRegistry.messageOf(EndedSessionRegistry.CONCURRENT);

    private static AuthController controller() {
        return new AuthController(Mockito.mock(TwoFactorConfigService.class));
    }

    private static Map<String, Object> loginModel(ExtendedModelMap m) {
        Map<String, Object> model = new LinkedHashMap<>(m);
        model.put("_csrf", new DashboardDetectSummaryTest.CsrfStub());
        return model;
    }

    @Test
    @DisplayName("컨트롤러: ?ended=concurrent 는 모달 문구로, 함께 온 일반 만료 문구는 지운다. 다른 코드는 카드 문구 그대로")
    void controllerRoutesConcurrentToModal() {
        ExtendedModelMap m = new ExtendedModelMap();
        controller().loginPage(null, null, null, "concurrent", null, m);
        assertEquals(MSG, m.get("endedModalMessage"));
        assertNull(m.get("expiredMessage"), "카드 문구와 모달에 같은 안내가 두 번 나오면 안 된다");

        ExtendedModelMap withExpired = new ExtendedModelMap();
        controller().loginPage(null, null, "true", "concurrent", null, withExpired);
        assertEquals(MSG, withExpired.get("endedModalMessage"));
        assertNull(withExpired.get("expiredMessage"), "다른 탭이 보낸 ?expired 문구도 지운다");

        ExtendedModelMap role = new ExtendedModelMap();
        controller().loginPage(null, null, null, "role", null, role);
        assertNull(role.get("endedModalMessage"), "역할 변경 등은 모달이 아니다");
        assertEquals("계정의 역할이 변경되었습니다. 재로그인 하세요.", role.get("expiredMessage"));
    }

    @Test
    @DisplayName("렌더: 모달은 서버가 open 으로 그린다(스크립트 없이도 보임). 문구 없으면 모달 마크업이 없다")
    void rendersOpenModalOnlyWhenEnded() {
        ExtendedModelMap m = new ExtendedModelMap();
        controller().loginPage(null, null, null, "concurrent", null, m);
        String html = DashboardDetectSummaryTest.render("login", loginModel(m));
        assertTrue(html.contains("class=\"modal-ov open\" id=\"endedModal\""), "열린 상태로 렌더");
        assertTrue(html.contains("role=\"alertdialog\""), "보조기기에 경고 대화상자로 알린다");
        assertTrue(html.contains(MSG), "모달 안 문구");
        assertTrue(html.contains("id=\"endedModalOk\""), "확인 버튼");
        assertFalse(html.contains("class=\"msg-disabled msg-multiline\">" + MSG), "카드 문구로 중복 표시하지 않는다");
        assertTrue(html.trim().endsWith("</html>"));

        ExtendedModelMap plain = new ExtendedModelMap();
        controller().loginPage(null, null, null, null, null, plain);
        assertFalse(DashboardDetectSummaryTest.render("login", loginModel(plain)).contains("id=\"endedModal\""),
                "평소 로그인 화면에는 모달이 없다");
    }

    @Test
    @DisplayName("스크립트: 열리면 확인 버튼에 포커스(Enter 로 닫기), Esc·확인으로 닫고 입력란으로 포커스를 돌린다")
    void scriptContract() throws IOException {
        String login = Files.readString(Path.of("src/main/resources/templates/login.html"), StandardCharsets.UTF_8);
        assertTrue(login.contains("onclick=\"closeEndedModal()\""), "확인 버튼");
        assertTrue(login.contains("function closeEndedModal()"), "닫기 함수");
        assertTrue(login.contains("if (ok) ok.focus();"), "열릴 때 확인 버튼 포커스 — autofocus·저장 사용자명 복원보다 뒤에 둔다");
        assertTrue(login.indexOf("if (ok) ok.focus();") > login.indexOf("passwordEl.focus();"),
                "저장 사용자명 복원의 비밀번호 포커스보다 뒤에 와야 확인 버튼이 포커스를 갖는다");
        assertTrue(login.contains("if (em && em.classList.contains('open')) { closeEndedModal(); return; }"), "Esc 로 닫기");
    }
}
