package com.heapdump.analyzer.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 대시보드 Recent Files 표시 개수 설정(2026-12-05) — {@code dashboard.history.max-display} 키는 예전부터 있었지만
 * 대시보드가 5 를 하드코딩해 아무 효과가 없었다. 런타임 설정 5곳 동기화(함정 40)와 화면·서버 허용값 정합성을 박아 둔다.
 */
class RecentFilesSettingTest {

    private static String read(String p) throws Exception {
        return Files.readString(Path.of(p), StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("허용값은 5·10·15·20 뿐이다")
    void onlyFourValuesAllowed() {
        for (int ok : new int[]{5, 10, 15, 20}) assertTrue(HeapDumpAnalyzerService.isRecentFilesAllowed(ok), ok + " 이 거부됐다");
        for (int bad : new int[]{-1, 0, 1, 4, 6, 25, 50, 100, Integer.MAX_VALUE}) {
            assertFalse(HeapDumpAnalyzerService.isRecentFilesAllowed(bad), bad + " 이 허용됐다");
        }
    }

    @Test
    @DisplayName("설정 화면 선택지가 서버 허용값과 1:1 이고 저장 배선이 있다")
    void settingsPageOptionsMatchServer() throws Exception {
        String html = read("src/main/resources/templates/settings.html");
        int from = html.indexOf("id=\"dashboardRecentFilesSelect\"");
        assertTrue(from > 0, "설정 화면에 Recent Files 개수 셀렉트가 없다");
        String sel = html.substring(from, html.indexOf("</select>", from));
        Matcher m = Pattern.compile("<option value=\"(\\d+)\"").matcher(sel);
        List<Integer> opts = new ArrayList<>();
        while (m.find()) opts.add(Integer.parseInt(m.group(1)));
        List<Integer> allowed = new ArrayList<>();
        for (int a : HeapDumpAnalyzerService.RECENT_FILES_ALLOWED) allowed.add(a);
        assertEquals(allowed, opts, "설정 화면 선택지와 서버 허용값이 다르다");
        assertTrue(html.contains("saveDashboardRecentFiles(this.value)")
                && html.contains("/api/settings/dashboard-recent-files?count=")
                && html.contains("selectOption('dashboardRecentFilesSelect'"), "저장·표시 배선이 없다");
    }

    @Test
    @DisplayName("5곳 동기화 — @Value · settings.json 저장/복원 · application.properties 왕복 · 앱/k8s 키 존재")
    void persistedEverywhere() throws Exception {
        String cfg = read("src/main/java/com/heapdump/analyzer/config/HeapDumpConfig.java");
        assertTrue(cfg.contains("@Value(\"${dashboard.history.max-display:5}\")") && cfg.contains("setDashboardHistoryMaxDisplay(int v)"),
                "HeapDumpConfig 의 @Value·setter 가 없다");
        String svc = read("src/main/java/com/heapdump/analyzer/service/HeapDumpAnalyzerService.java");
        assertTrue(svc.contains("settings.put(\"dashboardHistoryMaxDisplay\""), "settings.json 저장이 없다");
        assertTrue(svc.contains("saved.containsKey(\"dashboardHistoryMaxDisplay\")"), "settings.json 복원이 없다");
        assertTrue(svc.contains("updates.put(\"dashboard.history.max-display\""), "syncApplicationProperties 에 키가 없다");
        assertTrue(read("src/main/resources/application.properties").contains("\ndashboard.history.max-display="),
                "application.properties 에 키가 없다 — sync 는 치환 전용이라 조용히 유실된다");
        Path k8s = Path.of("/opt/genspark/heapApp_k8s/config/application.properties");
        if (Files.exists(k8s)) {
            assertTrue(Files.readString(k8s, StandardCharsets.UTF_8).contains("\ndashboard.history.max-display="), "k8s 원본에 키가 없다");
        }
        String api = read("src/main/java/com/heapdump/analyzer/controller/HeapSystemApiController.java");
        assertTrue(api.contains("settings.put(\"dashboardHistoryMaxDisplay\""), "GET /api/settings 가 값을 내리지 않는다");
        assertTrue(api.contains("action=dashboard-recent-files") && api.contains("AuthUtil.who(principal)"), "감사 로그(by=)가 없다");
    }

    @Test
    @DisplayName("대시보드가 개수를 하드코딩하지 않는다 — 모델과 템플릿 모두 설정값을 따른다")
    void dashboardUsesSetting() throws Exception {
        String view = read("src/main/java/com/heapdump/analyzer/controller/HeapDumpViewController.java");
        assertTrue(view.contains("analyzerService.getDashboardHistoryMaxDisplay()"), "모델이 설정값을 쓰지 않는다");
        assertFalse(view.contains("recent.size() > 5"), "Recent Files 개수 5 하드코딩이 남았다");
        String idx = read("src/main/resources/templates/index.html");
        assertFalse(idx.contains("${recentCount &gt; 5}"), "제목 줄 (n / 전체) 판정이 5 를 하드코딩한다");
    }

    /** 생성자 없이 만든 서비스에 실제 HeapDumpConfig 만 꽂는다 — 복원·getter 는 config 만 쓴다. */
    private static HeapDumpAnalyzerService bareService(com.heapdump.analyzer.config.HeapDumpConfig cfg) throws Exception {
        HeapDumpAnalyzerService svc = org.mockito.Mockito.mock(HeapDumpAnalyzerService.class, org.mockito.Mockito.CALLS_REAL_METHODS);
        Field f = HeapDumpAnalyzerService.class.getDeclaredField("config");
        f.setAccessible(true);
        f.set(svc, cfg);
        return svc;
    }

    @Test
    @DisplayName("settings.json 복원 — 허용값은 반영, 허용값 밖·숫자 아님은 현재값 유지 / getter 는 손으로 넣은 값을 1~20 으로 묶는다")
    void restoreAndClamp() throws Exception {
        com.heapdump.analyzer.config.HeapDumpConfig cfg = new com.heapdump.analyzer.config.HeapDumpConfig();
        cfg.setDashboardHistoryMaxDisplay(5);
        HeapDumpAnalyzerService svc = bareService(cfg);
        Method restore = HeapDumpAnalyzerService.class.getDeclaredMethod("restoreScalarSettings", Map.class);
        restore.setAccessible(true);

        restore.invoke(svc, Map.of("dashboardHistoryMaxDisplay", 15));
        assertEquals(15, cfg.getDashboardHistoryMaxDisplay());
        restore.invoke(svc, Map.of("dashboardHistoryMaxDisplay", "10"));
        assertEquals(10, cfg.getDashboardHistoryMaxDisplay(), "문자열 숫자도 복원돼야 한다");
        restore.invoke(svc, Map.of("dashboardHistoryMaxDisplay", 7));
        assertEquals(10, cfg.getDashboardHistoryMaxDisplay(), "허용값 밖은 무시돼야 한다");
        restore.invoke(svc, Map.of("dashboardHistoryMaxDisplay", "many"));
        assertEquals(10, cfg.getDashboardHistoryMaxDisplay(), "숫자 아님은 무시돼야 한다");

        cfg.setDashboardHistoryMaxDisplay(0);
        assertEquals(5, svc.getDashboardHistoryMaxDisplay(), "0 이하는 기본 5");
        cfg.setDashboardHistoryMaxDisplay(500);
        assertEquals(20, svc.getDashboardHistoryMaxDisplay(), "상한 20");
        cfg.setDashboardHistoryMaxDisplay(7);
        assertEquals(7, svc.getDashboardHistoryMaxDisplay(), "properties 에 손으로 넣은 1~20 값은 그대로 쓴다");
    }
}
