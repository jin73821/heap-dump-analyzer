package com.heapdump.analyzer.controller;

import com.heapdump.analyzer.service.HeapDumpAnalyzerService;
import com.heapdump.analyzer.service.HeapHistoryAggregator;
import com.heapdump.analyzer.service.JvmHeapInfoService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Set;

import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 분석 기록 일괄 삭제의 권한 범위 — {@code POST /api/history/bulk-delete} (보안 조치 S2-001·S2-004, 2026-12-13).
 *
 * <p>고정하는 계약: ① USER 가 'AI 채팅도 삭제'를 켜면 <b>본인 채팅만</b> 지운다(chatOwner=본인) — 채팅은 사용자별 비공개다
 * ② ADMIN 은 모든 사용자의 채팅을 지운다(chatOwner=null) ③ 덤프가 이미 지워진 기록(화면의 '기록 영구 삭제 (관리자)')은
 * USER 요청이면 지우지 않고 실패 건수로 알린다 ④ ADMIN 은 지워진 파일의 기록도 지운다.
 */
class HistoryDeleteScopeTest {

    private HeapDumpAnalyzerService heap;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        heap = Mockito.mock(HeapDumpAnalyzerService.class);
        mvc = MockMvcBuilders.standaloneSetup(new HeapHistoryApiController(heap,
                Mockito.mock(HeapHistoryAggregator.class), Mockito.mock(JvmHeapInfoService.class))).build();
        Mockito.when(heap.presentDumpFileNames()).thenReturn(Set.of("live.hprof"));
    }

    private static UsernamePasswordAuthenticationToken auth(String name, String role) {
        return new UsernamePasswordAuthenticationToken(name, null, List.of(new SimpleGrantedAuthority("ROLE_" + role)));
    }

    private org.springframework.test.web.servlet.ResultActions bulk(UsernamePasswordAuthenticationToken who, String files) throws Exception {
        return mvc.perform(post("/api/history/bulk-delete").principal(who).contentType(MediaType.APPLICATION_JSON)
                .content("{\"filenames\":[" + files + "],\"deleteHeapDump\":false,\"deleteAiChat\":true}"));
    }

    @Test
    @DisplayName("USER: 있는 파일은 본인 채팅만 지우고, 지워진 파일의 기록은 거부한다")
    void userScopedToOwnChatsAndLiveFiles() throws Exception {
        bulk(auth("alice", "USER"), "\"live.hprof\",\"gone.hprof\"")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(1))
                .andExpect(jsonPath("$.failed").value(1));

        Mockito.verify(heap).deleteHistory("live.hprof", false, true, "alice");
        Mockito.verify(heap, Mockito.never()).deleteHistory(Mockito.eq("gone.hprof"), anyBoolean(), anyBoolean(), nullable(String.class));
    }

    @Test
    @DisplayName("ADMIN: 모든 사용자 채팅을 지우고(chatOwner=null), 지워진 파일의 기록도 지운다")
    void adminDeletesAll() throws Exception {
        bulk(auth("root", "ADMIN"), "\"live.hprof\",\"gone.hprof\"")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(2))
                .andExpect(jsonPath("$.failed").value(0));

        Mockito.verify(heap).deleteHistory("live.hprof", false, true, null);
        Mockito.verify(heap).deleteHistory("gone.hprof", false, true, null);
        Mockito.verify(heap, Mockito.never()).presentDumpFileNames();
    }

    @Test
    @DisplayName("USER 의 deleteHistory 호출에는 절대 null(전체 사용자) 범위가 넘어가지 않는다")
    void userNeverGetsAllUsersScope() throws Exception {
        bulk(auth("alice", "USER"), "\"live.hprof\"").andExpect(status().isOk());

        Mockito.verify(heap, Mockito.never()).deleteHistory(anyString(), anyBoolean(), anyBoolean(), Mockito.isNull());
    }
}
