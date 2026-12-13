package com.heapdump.analyzer.service;

import com.heapdump.analyzer.controller.AccountRequestController;
import com.heapdump.analyzer.model.entity.AccountRequest;
import com.heapdump.analyzer.repository.AccountRequestRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 보안 조치 S2-009 (2026-12-13) — 계정 신청 공개 API 의 대기 총량 상한과 입력 길이·문자 검사.
 */
class AccountRequestLimitTest {

    private final AccountRequestRepository repo = mock(AccountRequestRepository.class);
    private final UserService users = mock(UserService.class);
    private final PasswordEncoder enc = mock(PasswordEncoder.class);
    private AccountRequestService svc;

    @BeforeEach
    void setUp() {
        svc = new AccountRequestService(repo, users, enc);
        when(enc.encode(any())).thenReturn("$enc$");
        when(repo.save(any(AccountRequest.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    @DisplayName("대기 신청이 상한이면 받지 않는다 — 이미 있는 사용자명이어도 같은 응답(존재 여부를 드러내지 않음)")
    void pendingLimit() {
        when(repo.countByStatus(AccountRequest.Status.PENDING)).thenReturn((long) AccountRequestService.MAX_PENDING);
        when(users.existsByUsername("taken")).thenReturn(true);

        assertThrows(AccountRequestService.PendingLimitException.class,
                () -> svc.submit("newbie", "Pass#1234", "", "", "10.0.0.1"));
        assertThrows(AccountRequestService.PendingLimitException.class,
                () -> svc.submit("taken", "Pass#1234", "", "", "10.0.0.1"));
        verify(repo, never()).save(any());
    }

    @Test
    @DisplayName("상한 아래면 종전대로 접수")
    void belowLimitAccepted() {
        when(repo.countByStatus(AccountRequest.Status.PENDING)).thenReturn((long) AccountRequestService.MAX_PENDING - 1);
        assertDoesNotThrow(() -> svc.submit("newbie", "Pass#1234", "새 사용자", "업무 분석\n담당", "10.0.0.1"));
        verify(repo).save(any());
    }

    @Test
    @DisplayName("표시 이름·사유 길이와 제어 문자 — 사유의 줄바꿈·탭은 허용")
    void detailsValidated() {
        assertThrows(IllegalArgumentException.class, () -> AccountRequestService.validateDetails("가".repeat(101), ""));
        assertThrows(IllegalArgumentException.class, () -> AccountRequestService.validateDetails("a\nb", ""));
        assertThrows(IllegalArgumentException.class, () -> AccountRequestService.validateDetails("", "x".repeat(501)));
        assertThrows(IllegalArgumentException.class, () -> AccountRequestService.validateDetails("", "a\u0000b"));
        assertDoesNotThrow(() -> AccountRequestService.validateDetails("가".repeat(100), "줄1\r\n줄2\t끝" + "x".repeat(480)));
        verify(repo, never()).save(any());
    }

    @Test
    @DisplayName("컨트롤러: 상한이면 429 와 안내 문구, 길이 초과는 400 과 그 사유")
    void controllerResponses() throws Exception {
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new AccountRequestController(svc)).build();
        when(repo.countByStatus(AccountRequest.Status.PENDING)).thenReturn((long) AccountRequestService.MAX_PENDING);
        mvc.perform(post("/api/account-requests").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"newbie\",\"password\":\"Pass#1234\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("관리자에게 문의")));

        when(repo.countByStatus(AccountRequest.Status.PENDING)).thenReturn(0L);
        mvc.perform(post("/api/account-requests").contentType(MediaType.APPLICATION_JSON).with(r -> { r.setRemoteAddr("10.0.0.2"); return r; })
                        .content("{\"username\":\"newbie\",\"password\":\"Pass#1234\",\"reason\":\"" + "x".repeat(501) + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("500자")));
    }
}
