package com.heapdump.analyzer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 메모 본문의 브라우저 보관(localStorage) 정리 계약 (보안 조사 S5-008, 2026-12-21).
 *
 * <p>메모장은 초안(창 인계)·백업(저장 실패 안전망)·되돌리기 스냅샷을 localStorage 에 본문째 남긴다.
 * 이것이 로그아웃 뒤에도 기한 없이 남아 공용 PC 의 다음 사용자가 읽을 수 있었다. 고친 뒤의 계약:
 * <ul>
 *   <li>키·보관 기한·형식은 {@code memo-local.js}({@code window.MemoLocal}) 한 곳에만 있다 — 로그인 화면도 같은 파일로 지운다.</li>
 *   <li>메모 화면 두 곳은 {@code memo-local.js} 를 {@code memo.js} 보다 먼저 싣는다(안 그러면 memo.js 가 저장소를 못 쓴다).</li>
 *   <li>로그인 화면은 {@code ?logout} 이면 전부, 아니면 기한 지난 것만 지운다. 주소의 {@code ?logout} 을 지우는
 *       스크립트보다 <b>먼저</b> 돌아야 한다.</li>
 * </ul>
 * 동작(기한 판정·정리 개수)은 node 로 실측했다 — CHANGELOG 2026-12-21.
 */
class MemoLocalStorageTest {

    private static final Path JS = Path.of("src/main/resources/static/js");
    private static final Path TPL = Path.of("src/main/resources/templates");

    private static String read(Path p) throws IOException {
        return Files.readString(p, StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("키 접두 3종과 보관 기한은 memo-local.js 에만 있다")
    void keysLiveOnlyInMemoLocal() throws IOException {
        String local = read(JS.resolve("memo-local.js"));
        assertTrue(local.contains("ML.PREFIX = { draft: 'memoDraft:', backup: 'memoBackup:', undo: 'memoUndo:' };"),
                "memo-local.js 의 키 접두가 바뀌었다 — 이미 브라우저에 있는 항목을 못 지운다");
        assertTrue(local.contains("ML.KEEP_MS = { draft: 10 * MINUTE, backup: 24 * HOUR, undo: 24 * HOUR };"),
                "보관 기한(초안 10분·백업/되돌리기 24시간)이 바뀌었다 — 문서(S5-008)와 함께 고칠 것");

        String memo = read(JS.resolve("memo.js"));
        for (String prefix : new String[] {"'memoDraft:'", "'memoBackup:'", "'memoUndo:'"}) {
            assertFalse(memo.contains(prefix), "memo.js 가 키를 직접 만든다: " + prefix);
        }
        assertTrue(memo.contains("window.MemoLocal.write('backup', username, text, Memo.localTs());"),
                "백업 저장이 MemoLocal 을 거치지 않는다");
        assertTrue(memo.contains("window.MemoLocal.take('draft', username);"), "초안 인계가 MemoLocal 을 거치지 않는다");
    }

    @Test
    @DisplayName("메모 화면 두 곳은 memo-local.js 를 memo.js 보다 먼저 싣는다")
    void memoPagesLoadMemoLocalFirst() throws IOException {
        for (String page : new String[] {"account.html", "account-memo.html"}) {
            String html = read(TPL.resolve(page));
            int local = html.indexOf("<script src=\"/js/memo-local.js?v=");
            int memo = html.indexOf("<script src=\"/js/memo.js?v=");
            assertTrue(local >= 0, page + " 에 memo-local.js 가 없다");
            assertTrue(memo > local, page + " 에서 memo-local.js 가 memo.js 보다 뒤에 있다");
        }
    }

    @Test
    @DisplayName("로그인 화면 — ?logout 이면 전부, 아니면 기한 지난 것만, 주소 정리보다 먼저")
    void loginPagePurgesBeforeUrlCleanup() throws IOException {
        String html = read(TPL.resolve("login.html"));
        int load = html.indexOf("<script src=\"/js/memo-local.js?v=");
        int purge = html.indexOf("window.MemoLocal.purge(/[?&]logout(=|&|$)/.test(location.search));");
        int cleanup = html.indexOf("window.history.replaceState({}, document.title, location.pathname);");
        assertTrue(load >= 0, "로그인 화면이 memo-local.js 를 싣지 않는다");
        assertTrue(purge > load, "정리 호출이 없거나 파일보다 앞에 있다");
        assertTrue(cleanup > purge, "?logout 을 지운 뒤에 정리하면 로그아웃을 알아보지 못한다");
    }
}
