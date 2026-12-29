package com.heapdump.analyzer;

import com.heapdump.analyzer.model.dto.AnalysisHistoryItem;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.thymeleaf.context.WebContext;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.spring6.expression.ThymeleafEvaluationContext;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;
import org.thymeleaf.web.IWebExchange;
import org.thymeleaf.web.servlet.JakartaServletWebApplication;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Files(Analysis Files) 페이지 렌더 스모크 (2026-09-17) — 목록 로딩 스피너 배선을 고정한다.
 *
 * <p>행은 서버 렌더지만 정렬·필터·페이지네이션은 {@code TableGrid} 가 하므로, 그 전까지
 * {@code #fileTableBody.tb-loading tr { display:none }} 가 행을 전부 감춘다. 종전에는 그 구간이
 * 빈 표로 보였다 — 스피너가 그 자리를 채운다.
 *
 * <p>고정하는 계약 2가지:
 * <ul>
 *   <li>스피너 행은 {@code #fileTableBody} 와 <b>별도 tbody</b> 에 있어야 한다. 같은 tbody 에 넣으면
 *       {@code initRows()} 의 {@code querySelectorAll('#fileTableBody tr')} 가 이 행을 데이터 행으로
 *       주워 담아 순번·페이지 건수가 어긋난다.</li>
 *   <li>스피너를 내리는 지점은 행을 드러내는 지점({@code tb-loading} 해제)과 <b>같은 콜백</b>이어야 한다.
 *       갈라 두면 렌더가 끝난 뒤에도 스피너가 남아 "아직 로딩 중"으로 읽힌다(rag-settings 색인
 *       스피너와 같은 계열의 결함).</li>
 * </ul>
 */
class FilesTemplateSmokeTest {

    public static final class CsrfStub {
        public String getToken()         { return "test-token"; }
        public String getHeaderName()    { return "X-CSRF-TOKEN"; }
        public String getParameterName() { return "_csrf"; }
    }

    private static String render(String template, Map<String, Object> model) {
        ClassLoaderTemplateResolver resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode(TemplateMode.HTML);
        resolver.setCharacterEncoding("UTF-8");
        SpringTemplateEngine engine = new SpringTemplateEngine();
        engine.setTemplateResolver(resolver);
        JakartaServletWebApplication app = JakartaServletWebApplication.buildApplication(new MockServletContext());
        IWebExchange exchange = app.buildExchange(new MockHttpServletRequest(), new MockHttpServletResponse());
        WebContext ctx = new WebContext(exchange);
        ctx.setVariable(ThymeleafEvaluationContext.THYMELEAF_EVALUATION_CONTEXT_CONTEXT_VARIABLE_NAME,
                new ThymeleafEvaluationContext(new StaticApplicationContext(), null));
        ctx.setVariable("_csrf", new CsrfStub());
        model.forEach(ctx::setVariable);
        return engine.process(template, ctx);
    }

    private static Map<String, Object> emptyModel() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("analysisHistory", Collections.emptyList());
        m.put("execFilenames", Collections.emptyList());
        m.put("coreExecSubrowMap", Collections.emptyMap());
        m.put("serverNames", Collections.emptyList());
        m.put("isAdmin", true);
        m.put("fileCount", 0);
        m.put("coreDumpCount", 0L);
        m.put("analyzedCount", 0L);
        m.put("totalSize", "0 B");
        m.put("diskSize", "0 B");
        m.put("hasCompressed", false);
        m.put("maxUploadSizeBytes", 5368709120L);
        m.put("maxUploadSizeGb", 5L);
        m.put("allowAllExtensions", false);
        return m;
    }

    /** GC 로그 묶음(대표 1 + 구성 2)이 든 목록 — 서랍 렌더 계약 확인용. */
    private static Map<String, Object> gcGroupModel() {
        AnalysisHistoryItem rep = gc("gc.log.0", null, 5);
        AnalysisHistoryItem m1 = gc("gc.log.3", "gc.log.0", null);
        AnalysisHistoryItem m2 = gc("gc.log.4", "gc.log.0", null);
        AnalysisHistoryItem solo = gc("other.log", null, null);
        Map<String, Object> m = emptyModel();
        m.put("analysisHistory", List.of(rep, m1, m2, solo));
        return m;
    }

    private static AnalysisHistoryItem gc(String fn, String partOf, Integer members) {
        AnalysisHistoryItem i = new AnalysisHistoryItem();
        i.setFileType("gclog");
        i.setFilename(fn);
        i.setStatus("NOT_ANALYZED");
        i.setFormattedSize("48 KB");
        i.setFormattedDate("2026-09-21 16:45");
        i.setLastModified(1_758_000_000_000L);
        i.setServerName("guacmg1t");
        i.setPartOf(partOf);
        i.setMemberCount(members);
        return i;
    }

    private static AnalysisHistoryItem sos(String fn, String status, boolean deleted) {
        AnalysisHistoryItem i = gc(fn, null, null);
        i.setFileType("sosreport");
        i.setStatus(status);
        i.setFileDeleted(deleted);
        return i;
    }

    /** 표의 한 행(tr) 마크업만 잘라 낸다. */
    private static String row(String html, String fn) {
        int at = html.indexOf("data-name=\"" + fn + "\"");
        assertTrue(at > 0, fn + " 행이 없다");
        return html.substring(html.lastIndexOf("<tr", at), html.indexOf("</tr>", at));
    }

    @Test
    @DisplayName("sosreport 탭 — 행 배지·버튼이 전용 화면·API 로 가고, 건수·필터·순번·일괄 작업이 힙과 섞이지 않는다")
    void sosReportRowsAndTab() {
        Map<String, Object> m = emptyModel();
        m.put("analysisHistory", List.of(sos("sosreport-new.tar.xz", "NOT_ANALYZED", false), sos("sosreport-run.tar.xz", "ANALYZING", false),
                sos("sosreport-ok.tar.xz", "SUCCESS", false), sos("sosreport-gone.tar.xz", "NOT_ANALYZED", true)));
        String h = render("files", m);

        String fresh = row(h, "sosreport-new.tar.xz");
        assertTrue(fresh.contains("data-file-type=\"sosreport\"") && fresh.contains("class=\"sosreport-badge\">SOS</span>"), "배지");
        assertTrue(fresh.contains("href=\"/sosreport/analyze/sosreport-new.tar.xz?start=1\"") && fresh.contains("data-kind=\"sosreport\""), "분석 시작");
        assertTrue(fresh.contains("'sosreport');return false;") && fresh.contains("confirmSosReportDelete("), "다운로드·삭제");
        assertFalse(fresh.contains("openClassifyModal("), "sosreport 는 다른 유형으로 내보내지 않는다");
        assertFalse(fresh.contains("href=\"/analyze/") || fresh.contains("confirmDelete("), "힙 경로 버튼이 섞였다");
        assertTrue(row(h, "sosreport-run.tar.xz").contains("분석 진행 확인"));
        assertTrue(row(h, "sosreport-ok.tar.xz").contains("href=\"/sosreport/analyze/sosreport-ok.tar.xz\""));
        String gone = row(h, "sosreport-gone.tar.xz");
        assertTrue(gone.contains("기록 영구 삭제") && !gone.contains("title=\"Download\"") && !gone.contains("?start=1\""), "삭제된 파일은 기록 삭제만");

        int td = h.indexOf("data-tab=\"threaddump\""), so = h.indexOf("data-tab=\"sosreport\""), ot = h.indexOf("data-tab=\"others\"");
        assertTrue(td > 0 && td < so && so < ot, "탭 순서 Thread Dump → sosreport → Others");
        assertTrue(h.contains("else if (t === 'sosreport') sos++;") && h.contains("heap + core + gc + td + others + sos"), "건수");
        assertEquals(2, h.split("sosreport: 'sosreport'", -1).length - 1, "탭 클릭·저장된 탭 복원의 업로드 모드");
        assertEquals(2, h.split("_activeTab === 'threaddump' \\|\\| _activeTab === 'sosreport'\\)", -1).length - 1, "AI 열 숨김 두 곳");
        assertTrue(h.contains("if (t === 'sosreport') return 'S';") && h.contains("O: [], S: [] }"), "순번 접두 S");
        assertTrue(h.contains("'/api/sosreport/download/' + encodeURIComponent(filename)") && h.contains(": fileType === 'sosreport' ? 'sosreport'"), "다운로드 경로");
        assertTrue(h.contains("isSosRow(c) ? '/api/sosreport/'") && h.contains("!isTdRow(c) && !isSosRow(c)"), "일괄 삭제가 힙 API 로 새지 않는다");
        assertTrue(h.contains("<option value=\"sosreport\">sosreport</option>") && h.contains("id=\"classifySosIn\""), "분류 옵션·안내");
    }

    @Test
    @DisplayName("★ GC 로그 묶음은 Files 목록에서도 서랍으로 보인다 — 구성 파일은 사라지지 않는다")
    void gcLogGroupRendersAsDrawer() {
        String h = render("files", gcGroupModel());

        // 구성 파일은 목록에서 빠지지 않는다(파일 관리 화면이므로 어떤 파일도 사라지면 안 된다)
        assertTrue(h.contains("data-name=\"gc.log.3\""), "구성 파일 행이 통째로 빠졌다");
        assertTrue(h.contains("data-name=\"gc.log.4\""), "구성 파일 행이 통째로 빠졌다");
        // 부모를 가리키는 표시가 있어야 JS 가 서랍으로 접는다
        assertTrue(h.contains("data-parent-group=\"gc.log.0\""), "구성 파일이 부모를 모른다 — 서랍이 만들어지지 않는다");
        assertTrue(h.contains("gclog-subrow"), "구성 파일 행에 서브행 클래스가 없다");
        // 대표에는 토글과 묶음 배지
        assertTrue(h.contains("filesToggleGroup(event, this)"), "대표 행에 펼침 토글이 없다");
        assertTrue(h.contains("aria-expanded=\"false\""), "토글 초기 상태(접힘)가 없다");
        assertTrue(h.contains("5개 이어붙임"), "묶음 배지가 없다");
        assertTrue(h.contains("&rarr; gc.log.0") || h.contains("→ gc.log.0"), "구성 파일에 대표 표시가 없다");
        // 묶음이 아닌 GC 로그에는 토글이 붙지 않는다
        assertEquals(1, h.split("onclick=\"filesToggleGroup", -1).length - 1, "토글이 묶음 아닌 행에도 붙었다");
    }

    @Test
    @DisplayName("★ 이어 붙인 스레드 덤프 묶음도 Files 목록에서 서랍으로 보인다(2026-12-03) — 구성 파일은 사라지지 않는다")
    void threadDumpGroupRendersAsDrawer() throws Exception {
        AnalysisHistoryItem rep = gc("rep.txt", null, 3);
        AnalysisHistoryItem m1 = gc("part2.txt", "rep.txt", null);
        AnalysisHistoryItem m2 = gc("part3.txt", "rep.txt", null);
        AnalysisHistoryItem solo = gc("solo.txt", null, null);
        for (AnalysisHistoryItem i : List.of(rep, m1, m2, solo)) i.setFileType("threaddump");
        Map<String, Object> m = emptyModel();
        m.put("analysisHistory", List.of(rep, m1, m2, solo));
        String h = render("files", m);

        assertTrue(h.contains("data-name=\"part2.txt\"") && h.contains("data-name=\"part3.txt\""), "구성 파일 행이 통째로 빠졌다");
        assertTrue(h.contains("data-parent-group=\"rep.txt\""), "구성 파일이 대표를 모른다 — 서랍이 만들어지지 않는다");
        assertEquals(1, h.split("onclick=\"filesToggleGroup", -1).length - 1, "대표 행에만 펼침 토글이 붙어야 한다");
        assertTrue(h.contains("3개 이어붙임"), "묶음 배지가 없다");
        assertTrue(h.contains("&rarr; rep.txt") || h.contains("→ rep.txt"), "구성 파일에 대표 표시가 없다(고아 행이면 이것뿐이다)");
        // 서버가 스레드 덤프 기록의 묶음 정보를 Files 목록에 싣는다
        String ctl = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/java/com/heapdump/analyzer/controller/HeapDumpViewController.java"));
        int td = ctl.indexOf("private List<AnalysisHistoryItem> buildThreadDumpHistory(");
        String body = ctl.substring(td, ctl.indexOf("result.add(item);", td));
        assertTrue(body.contains("item.setPartOf(e.getPartOf());") && body.contains("item.setMemberCount(e.getMemberCount());"),
                "스레드 덤프 기록의 part_of·member_count 를 Files 목록에 싣지 않는다");
    }

    @Test
    @DisplayName("서랍 배선: 부모당 하위 행 배열 · 고아 행 복구 · 접을 때 선택 해제")
    void drawerWiringContracts() {
        String h = render("files", gcGroupModel());
        assertTrue(h.contains("function parentOfRow"), "부모 판정이 한 곳에 모이지 않았다");
        assertTrue(h.contains("_subrowMap[parent] = _subrowMap[parent] || []"), "하위 행이 부모당 1개로 덮어써진다");
        // ⚠ 부모가 목록에 없는 하위 행을 최상위로 되돌리지 않으면 파일이 조용히 사라진다
        assertTrue(h.contains("부모가 목록에 없는 하위 행은 최상위로 되돌린다"), "고아 행 복구가 없다");
        assertTrue(h.contains("filesOpenGroups"), "펼침 상태 저장 키가 없다");
        assertTrue(h.contains("if (_sel && _sel.active) _sel.updateCount();"), "접을 때 선택 카운트를 갱신하지 않는다");
        // gc-log.css 는 이 페이지에 없으므로 토글 CSS 를 페이지가 갖고 있어야 한다(함정 17 계열)
        assertTrue(h.contains(".hi-group-toggle[aria-expanded=\"true\"]"), "토글 회전 CSS 가 없다 — 민짜 버튼이 된다");
        assertTrue(h.contains(".gclog-subrow {"), "서브행 CSS 가 없다");
    }

    @Test
    @DisplayName("★ 서랍을 펼쳐도 표가 흔들리지 않는다 — 열 폭은 헤더가 정하고, 펼침·접힘은 연출 뒤 원래 DOM 으로 돌아온다")
    void drawerKeepsTableStableAndAnimates() {
        String h = render("files", gcGroupModel());

        // 자동 레이아웃으로 돌아가면 구성 파일의 긴 이름이 파일명 열을 키워 나머지 열이 전부 움직인다
        assertTrue(h.contains("table-layout: fixed"), "열 폭이 내용을 따라간다 — 서랍을 펼칠 때 열이 흔들린다");
        for (String col : List.of("td-seq", "col-osize", "col-compressed", "col-ai", "col-hide-sm", "col-date", "col-actions")) {
            assertTrue(h.contains(".ftable th." + col), "헤더 폭이 없다: " + col);
        }
        assertTrue(h.contains("<th class=\"col-osize sortable\""), "원본 크기 헤더가 폭 규칙에 연결되지 않았다");
        assertTrue(h.contains("<th class=\"col-actions\">"), "작업 헤더가 폭 규칙에 연결되지 않았다");

        // 파일명 칸은 한 줄 — 줄바꿈되면 행 높이가 행마다 달라진다. 잘린 이름은 title 로 볼 수 있어야 한다
        assertTrue(h.contains("<div class=\"fname-line\">"), "파일명 칸이 한 줄 구조가 아니다");
        assertTrue(h.contains("/js/name-tip.js"), "말줄임된 파일명의 전체 이름을 볼 방법이 없다");
        assertTrue(h.contains("NameTip.attach("), "이름 툴팁이 표에 연결되지 않았다");
        assertFalse(h.contains("title=\"gc.log.3\""), "네이티브 title 이 이름 툴팁과 겹쳐 뜬다");
        assertTrue(h.contains(".fname-line { display: contents; }"), "모바일 카드에서 flex 항목 구조가 깨진다");

        // 구성 파일 행 색은 일반 행 hover(#F9FAFB)와 달라야 하고, !important 라 hover 도 같이 줘야 바뀐다
        assertTrue(h.contains(".gclog-subrow { background: #EEF2FF !important; }"), "구성 파일 행 배경이 hover 색과 구분되지 않는다");
        assertTrue(h.contains(".gclog-subrow:hover { background: #E0E7FF !important; }"), "구성 파일 행에 마우스를 올려도 색이 바뀌지 않는다");

        // 서랍 안에서만 '→ 대표' 를 숨긴다 — 고아 행은 어느 묶음 소속인지 알 방법이 그 배지뿐이다
        assertTrue(h.contains(".in-drawer .gclog-partof-badge { display: none; }"), "서랍 안 중복 배지가 폭을 차지한다");
        assertTrue(h.contains("r.classList.add('in-drawer')"), "서랍 행 표시가 없다");

        // 연출 배선 — 재렌더 전에 마감해야 감싼 셀이 남지 않고, 숨은 탭에서도 끝나야 한다
        assertTrue(h.contains("drawerSlide(name, tr, open);"), "토글이 연출을 거치지 않는다");
        assertTrue(h.contains("drawerFlush();   // 연출 중인 행을 먼저 마감한다"), "재렌더가 연출 중인 셀을 건드린다");
        assertTrue(h.contains("Common.reduceMotion()"), "동작 줄이기를 따르지 않는다");
        assertTrue(h.contains("Common.afterMotion(watched, 'transitionend', DRAWER_MS"), "끝 이벤트 상한이 없다 — 숨은 탭에서 멈춘다");
        assertTrue(h.contains("!== 'table-row'"), "모바일 카드에서 셀을 감싸 레이아웃이 깨진다");
    }

    @Test
    @DisplayName("파일명: 분석이 끝난 파일은 이름이 결과 보기 링크 — 주소가 결과 보기 버튼과 같고, 끝나지 않은 파일은 링크가 아니다")
    void nameLinksToResult() {
        Map<String, String> paths = new java.util.LinkedHashMap<>();
        paths.put("heapdump", "/analyze/result/");
        paths.put("coredump", "/core-dump/analyze/");
        paths.put("gclog", "/gc-log/analyze/");
        paths.put("threaddump", "/thread-dump/analyze/");
        paths.put("sosreport", "/sosreport/analyze/");
        paths.put("others", "/analyze/result/");
        for (Map.Entry<String, String> p : paths.entrySet()) {
            for (String status : List.of("SUCCESS", "ERROR", "ANALYZING", "NOT_ANALYZED")) {
                AnalysisHistoryItem it = gc("a b#1.x", null, null);
                it.setFileType(p.getKey());
                it.setStatus(status);
                Map<String, Object> m = emptyModel();
                m.put("analysisHistory", List.of(it));
                String h = render("files", m);
                String where = p.getKey() + "/" + status, href = "href=\"" + p.getValue() + "a%20b%231.x\"";
                java.util.regex.Matcher a = java.util.regex.Pattern.compile("<a class=\"fname fname-link\" ([^>]*)>a b#1.x</a>").matcher(h);
                if ("SUCCESS".equals(status)) {
                    assertTrue(a.find(), where + " 이름이 링크가 아니다");
                    assertEquals(href, a.group(1).trim(), where);
                    assertTrue(java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(href) + "\\s+class=\"fb v\"").matcher(h).find(),
                            where + " 결과 보기 버튼과 주소가 다르다");
                } else {
                    assertFalse(a.find(), where + " 결과가 없는데 이름이 링크다");
                    assertTrue(h.contains(">a b#1.x</span>"), where + " 이름이 보이지 않는다");
                }
            }
        }
    }

    @Test
    @DisplayName("이름 툴팁: 사내 HTTP 에서도 복사되고, 팝오버는 표에 잘리지 않는다")
    void nameTipContracts() throws Exception {
        String js = new String(FilesTemplateSmokeTest.class.getResourceAsStream("/static/js/name-tip.js").readAllBytes(),
                java.nio.charset.StandardCharsets.UTF_8);
        // ⚠ navigator.clipboard 는 보안 컨텍스트 전용이다 — 폴백이 없으면 HTTP 운영에서 복사 버튼이 죽는다
        assertTrue(js.contains("document.execCommand('copy')"), "HTTP 환경 복사 폴백이 없다");
        assertTrue(js.contains("navigator.clipboard && navigator.clipboard.writeText"), "clipboard API 존재 확인이 없다");
        // 표가 overflow 컨테이너 안이라 body 직속이어야 잘리지 않는다
        assertTrue(js.contains("document.body.appendChild(el)"), "팝오버가 표 안에 있으면 잘린다");
        // 이름이 결과 보기 링크면 클릭을 가로채지 않는다 — 대신 떠 있는 팝오버에서 복사한다
        assertTrue(js.contains("if (!node || isLink(node) || !isTruncated(node)) return;"), "잘린 이름을 눌러도 결과로 이동하지 않는다");
        // 잘리지 않은 이름에는 뜨지 않아야 한다
        assertTrue(js.contains("isTruncated(node)"), "잘린 이름만 고르는 판정이 없다");
        assertTrue(js.contains("el.classList.toggle('pinned', on)"), "고정 상태가 없다");
    }

    @Test
    @DisplayName("files: 끝까지 렌더되고 목록 로딩 스피너는 표 밖 블록이다")
    void filesRendersWithLoadingSpinner() {
        String h = render("files", emptyModel());

        assertTrue(h.trim().endsWith("</html>"), "렌더 미완 — 템플릿 파싱 실패 가능(함정 23)");
        assertFalse(h.contains("[["), "인라인 표현식으로 해석될 '[[' 가 남아 있다");

        // 스피너 자체
        assertTrue(h.contains("<div id=\"fileLoading\">"), "로딩 블록 부재");
        assertTrue(h.contains("class=\"tb-spinner\""), "스피너 엘리먼트 부재");
        assertTrue(h.contains("파일 목록을 불러오는 중"), "로딩 문구 부재");
        assertTrue(h.contains("@keyframes tb-spin"), "스피너 회전 애니메이션 부재 — common.css 에는 없다");

        // ⚠ 표 밖 계약(2026-12-18): 표 안 colspan 로딩 행은 숨은 선택 열 때문에 머리글보다 칸이 많아 빈 열을 만들었고,
        //    파일명 열이 그 빈 열과 폭을 반씩 나눠 행이 나타나는 순간 오른쪽 열이 전부 옮겨 갔다(새로고침 깜빡임).
        int tableClose = h.indexOf("</table>", h.indexOf("id=\"filesTable\""));
        int loading    = h.indexOf("<div id=\"fileLoading\">");
        assertTrue(tableClose > 0 && loading > tableClose, "로딩 스피너가 표 안에 있다 — 빈 열이 생겨 열 위치가 흔들린다");
        String table = h.substring(h.indexOf("id=\"filesTable\""), tableClose);
        assertFalse(table.contains("colspan="), "표 안에 colspan 행이 생겼다 — 보이는 열 수(7~9)와 어긋나면 빈 열이 생긴다");
        assertFalse(h.contains("fileLoadingBody"), "옛 로딩 tbody 가 남아 있다");
        // 행이 나타나며 세로 스크롤바가 생겨도 열·상단바가 옮겨 가지 않게 스크롤바를 처음부터 둔다
        // (scrollbar-gutter 는 position:fixed 상단바에 적용되지 않아 오른쪽 버튼이 여전히 움직였다)
        assertTrue(h.contains("html { overflow-y: scroll; }"), "세로 스크롤바 고정이 빠졌다 — 행 표시 순간 열·상단바가 15~17px 옮겨 간다");
    }

    @Test
    @DisplayName("files: 저장된 탭이 AI 열을 숨기는 탭이면 첫 페인트 전에 숨기고, initRows 가 표 클래스로 넘겨받은 뒤 지운다")
    void savedTabHidesAiColumnBeforeFirstPaint() {
        String h = render("files", emptyModel());

        int head = h.indexOf("</head>");
        int pre  = h.indexOf("document.documentElement.classList.add('files-hide-ai')");
        assertTrue(pre > 0 && pre < head, "첫 페인트 전(<head>)에 AI 열 숨김 표시를 붙여야 한다");
        String preScript = h.substring(h.lastIndexOf("<script>", pre), pre);
        assertTrue(preScript.contains("localStorage.getItem('filesActiveTab')")
                && preScript.contains("t === 'others' || t === 'gclog' || t === 'threaddump' || t === 'sosreport'"),
                "숨김 판정이 탭 클릭·initRows 의 hide-ai-col 조건과 같아야 한다");
        assertTrue(h.contains("html.files-hide-ai .ftable th.col-ai,") && h.contains("html.files-hide-ai .ftable td.col-ai { display: none; }"),
                "html.files-hide-ai 가 AI 열을 숨기는 규칙 부재");

        // initRows: 표에 hide-ai-col 을 붙인 뒤에 지워야 한다(남으면 'All' 탭에서도 AI 열이 안 나온다)
        int init = h.indexOf("function initRows()");
        int add  = h.indexOf("table.classList.add('hide-ai-col')", init);
        int rm   = h.indexOf("document.documentElement.classList.remove('files-hide-ai')", init);
        int grid = h.indexOf("_grid.init(_grid.allRows)", init);
        assertTrue(init > 0 && add > init && rm > add && rm < grid, "initRows 가 표 클래스로 넘겨받은 직후 지워야 한다");
    }

    @Test
    @DisplayName("files: 스피너 해제가 행을 드러내는 콜백(onRenderStart)과 같은 지점에 배선돼 있다")
    void spinnerIsClearedBySameSignalThatRevealsRows() {
        String h = render("files", emptyModel());

        int cb = h.indexOf("onRenderStart: function()");
        assertTrue(cb > 0, "TableGrid onRenderStart 콜백 부재");
        String body = h.substring(cb, Math.min(h.length(), cb + 400));

        assertTrue(body.contains("classList.remove('tb-loading')"), "행 표시 해제가 사라졌다");
        assertTrue(body.contains("getElementById('fileLoading')"),
                "스피너 해제가 onRenderStart 밖으로 나갔다 — 두 신호가 갈리면 스피너가 영원히 남는다");

        // 행을 숨기는 규칙은 그대로 살아 있어야 한다(초기 flash 방지).
        assertTrue(h.contains("#fileTableBody.tb-loading tr { display: none; }"), "초기 행 숨김 규칙 부재");
    }
}
