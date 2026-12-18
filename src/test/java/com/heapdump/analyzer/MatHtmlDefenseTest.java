package com.heapdump.analyzer;

import com.heapdump.analyzer.util.HtmlSanitizer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 보안 조치 S3-013 (2026-12-18) — MAT HTML 심층 방어.
 * <ul>
 *   <li>정제기(th:utext·컴포넌트 상세)에 {@code javascript:} URL 이 남지 않는다.</li>
 *   <li>MAT 원문 페이지(/report/{f}/mat-page/**)는 해시 기반 CSP 로 MAT 의 code.js·인라인 핸들러 두 종류만 실행된다.</li>
 *   <li>스택 모달 폴백은 MAT 원문을 innerHTML 로 넣지 않는다.</li>
 * </ul>
 */
class MatHtmlDefenseTest {

    private static final Path ROOT = Path.of("src/main");

    private static String read(String rel) throws IOException {
        return Files.readString(ROOT.resolve(rel), StandardCharsets.UTF_8);
    }

    // ── 정제기 ─────────────────────────────────────────────────────

    @Test
    @DisplayName("정제기: javascript: 링크는 어떤 표기로도 남지 않는다(종전엔 javascript:alert%281%29 로 남았다)")
    void sanitizerDropsJavascriptUrls() {
        String[] evil = {
                "<a href=\"javascript:alert(1)\">x</a>",
                "<a href=\"JaVaScRiPt:alert(1)\">x</a>",
                "<a href=\" javascript:alert(1)\">x</a>",
                "<a href=\"java&#x09;script:alert(1)\">x</a>",
                "<a href='javascript:alert(1)'>x</a>",
        };
        for (String in : evil) {
            String out = HtmlSanitizer.sanitize("<div>" + in + "</div>");
            assertFalse(out.toLowerCase().contains("javascript"), in + " → " + out);
            assertTrue(out.contains("x"), "링크 글자는 남는다: " + out);
        }
    }

    @Test
    @DisplayName("정제기: MAT 내부 링크(상대경로·#·mat://)는 href 를 지우고 http(s) 링크는 그대로 둔다")
    void sanitizerKeepsHttpDropsOthers() {
        String out = HtmlSanitizer.sanitize("<div>"
                + "<a href=\"pages/Top_Consumers5.html\">top</a>"
                + "<a href=\"#\">hash</a>"
                + "<a href=\"mat://object/0x1\">java.util.HashMap</a>"
                + "<a href=\"https://eclipse.dev/mat/\">mat</a>"
                + "</div>");
        assertFalse(out.contains("pages/Top_Consumers5.html"), out);
        assertFalse(out.contains("href=\"#\""), out);
        assertFalse(out.contains("mat://"), out);
        assertFalse(out.contains("javascript"), out);
        assertTrue(out.contains("href=\"https://eclipse.dev/mat/\""), out);
        assertTrue(out.contains(">top<") && out.contains(">hash<") && out.contains("java.util.HashMap"), out);
    }

    @Test
    @DisplayName("정제기: 스크립트·이벤트 속성은 여전히 지운다(회귀)")
    void sanitizerStillStripsScripts() {
        String out = HtmlSanitizer.sanitize("<table><tr><td><img src=x onerror=alert(1)>"
                + "<script>alert(2)</script><span onclick=\"alert(3)\">c</span></td></tr></table>");
        assertFalse(out.contains("onerror") || out.contains("<script") || out.contains("onclick"), out);
    }

    // ── mat-page CSP ──────────────────────────────────────────────

    private static Class<?> controller() throws ClassNotFoundException {
        return Class.forName("com.heapdump.analyzer.controller.HeapReportApiController");
    }

    private static String staticString(String field) throws Exception {
        Field f = controller().getDeclaredField(field);
        f.setAccessible(true);
        return (String) f.get(null);
    }

    private static String call(String method, String arg) throws Exception {
        Method m = controller().getDeclaredMethod(method, String.class);
        m.setAccessible(true);
        return (String) m.invoke(null, arg);
    }

    private static String sha256(String s) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        return "'sha256-" + Base64.getEncoder().encodeToString(d) + "'";
    }

    @Test
    @DisplayName("mat-page CSP: 인라인은 MAT 핸들러 두 해시만, unsafe-inline·unsafe-eval 없음, 액자는 같은 출처만")
    void matPageCspShape() throws Exception {
        String csp = staticString("MAT_PAGE_CSP");
        String scriptSrc = csp.substring(csp.indexOf("script-src"), csp.indexOf(';', csp.indexOf("script-src")));
        assertFalse(scriptSrc.contains("'unsafe-inline'"), scriptSrc);
        assertFalse(scriptSrc.contains("'unsafe-eval'"), scriptSrc);
        assertTrue(scriptSrc.contains(sha256("preparepage();")), "MAT 본문 onload 해시");
        assertTrue(scriptSrc.contains(sha256("hide(this, this.dataset.matExp); return false;")), "펼치기 onclick 해시");
        assertTrue(csp.contains("object-src 'none'") && csp.contains("base-uri 'none'"));
        assertTrue(csp.contains("frame-ancestors 'self'"));
    }

    @Test
    @DisplayName("mat-page: MAT 펼치기 onclick 은 해시 하나로 묶이는 고정 문자열이 되고, 다른 핸들러는 바꾸지 않는다")
    void matInlineHandlersNormalized() throws Exception {
        String in = "<h5><a href=\"#\" onclick=\"hide(this, 'exp2'); return false;\" title=\"hide / unhide\">a</a></h5>"
                + "<a href=\"#\" onclick=\"hide(this, 'exp14'); return false;\">b</a>"
                + "<img src=x onerror=\"hide(this, 'exp3'); alert(1)\">";
        String out = call("normalizeMatInlineHandlers", in);
        assertTrue(out.contains("data-mat-exp=\"exp2\" onclick=\"hide(this, this.dataset.matExp); return false;\""), out);
        assertTrue(out.contains("data-mat-exp=\"exp14\""), out);
        assertFalse(out.contains("'exp2'") || out.contains("'exp14'"), out);
        // 모양이 다른 핸들러는 그대로 둔다 — CSP 해시와 맞지 않아 브라우저가 막는다
        assertTrue(out.contains("onerror=\"hide(this, 'exp3'); alert(1)\""), out);
    }

    @Test
    @DisplayName("mat-page: mat:// 링크는 href 를 떼고 data-mat-link 만 남긴다(javascript: URL 을 만들지 않는다)")
    void matProtocolLinksWithoutJavascriptUrl() throws Exception {
        String out = call("suppressMatProtocolLinks",
                "<a href=\"mat://query/heap_dump_overview\" title=\"Open\"><img src=\"img/open.gif\"></a>"
                        + "<a href=\"mat://object/0x7f\">java.util.HashMap</a>");
        assertFalse(out.contains("mat://") || out.contains("javascript"), out);
        assertEquals(2, out.split("data-mat-link=\"1\"", -1).length - 1, out);
    }

    // ── 화면 쪽 ───────────────────────────────────────────────────

    @Test
    @DisplayName("analyze.js: 스택 모달 폴백은 글자만 넣고, iframe 클래스 링크는 data-mat-link 로 찾는다")
    void analyzeJsFallbackIsText() throws Exception {
        String js = read("resources/static/js/analyze.js");
        int at = js.indexOf("wrap.className = 'stm-fallback'");
        assertTrue(at > 0);
        String block = js.substring(at, js.indexOf("bodyEl.appendChild(wrap)", at));
        assertFalse(block.contains("wrap.innerHTML") || block.contains("innerHTML = html"),
                "MAT 원문을 innerHTML 로 넣으면 안 된다: " + block);
        assertTrue(block.contains("textContent = _matHtmlToText(html)"), block);
        assertTrue(js.contains("querySelectorAll('a[data-mat-link], a[href=\"javascript:void(0)\"]')"));
    }
}
