package com.heapdump.analyzer.controller;

import com.heapdump.analyzer.util.PublicErrors;
import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.model.HeapAnalysisResult;
import com.heapdump.analyzer.model.HeapDumpFile;
import com.heapdump.analyzer.model.dto.AnalysisHistoryItem;
import com.heapdump.analyzer.model.dto.ClassDiff;
import com.heapdump.analyzer.model.dto.DetectionAggregate;
import com.heapdump.analyzer.model.dto.HistogramDiff;
import com.heapdump.analyzer.model.dto.KpiDiff;
import com.heapdump.analyzer.model.dto.RecentFileItem;
import com.heapdump.analyzer.model.dto.SuspectDiff;
import com.heapdump.analyzer.model.entity.CoreDumpAnalysisEntity;
import com.heapdump.analyzer.service.ComparisonHistoryService;
import com.heapdump.analyzer.service.CoreDumpAnalyzerService;
import com.heapdump.analyzer.service.HeapDumpAnalyzerService;
import com.heapdump.analyzer.service.LlmConfigService;
import com.heapdump.analyzer.service.HeapHistoryAggregator;
import com.heapdump.analyzer.service.RagConfigService;
import com.heapdump.analyzer.service.PdfReportService;
import com.heapdump.analyzer.util.AuthUtil;
import com.heapdump.analyzer.util.FileTypeRules;
import com.heapdump.analyzer.util.FilenameValidator;
import com.heapdump.analyzer.util.FormatUtils;
import com.heapdump.analyzer.util.WasInstanceName;
import com.heapdump.analyzer.util.HttpHeaderValues;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Heap Dump Analyzer View Controller (Phase 4B).
 *
 * Thymeleaf 페이지 렌더 + form POST → redirect 액션만 담당.
 * REST API · SSE · 바이너리/iframe 컨텐츠는 6 개 API 컨트롤러로 도메인 분리됨 (Phase 4B-2).
 */
@Controller
public class HeapDumpViewController {

    private static final Logger logger = LoggerFactory.getLogger(HeapDumpViewController.class);

    private final HeapDumpAnalyzerService analyzerService;
    private final LlmConfigService llmConfig;
    private final HeapDumpConfig config;
    private final PdfReportService pdfReportService;
    private final HeapHistoryAggregator aggregator;
    private final ComparisonHistoryService comparisonHistoryService;
    private final CoreDumpAnalyzerService coreDumpService;
    private final RagConfigService ragConfig;
    private final com.heapdump.analyzer.service.JvmHeapInfoService jvmHeapInfoService;

    /** GC 로그 매칭 뷰(2026-09-14) — 선택 주입. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.heapdump.analyzer.service.AlertBoardService alertBoardService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.heapdump.analyzer.service.GcLogMatchService gcLogMatchService;

    /** Files 페이지 GC Log 탭(2026-09-14) — 선택 주입. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.heapdump.analyzer.service.GcLogAnalyzerService gcLogAnalyzerService;

    /** Files 페이지 스레드 덤프 탭(2026-11-26) — 선택 주입. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.heapdump.analyzer.service.ThreadDumpAnalyzerService threadDumpAnalyzerService;

    /** Files 페이지 sosreport 탭(2026-12-23) — 선택 주입. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.heapdump.analyzer.service.SosReportAnalyzerService sosReportAnalyzerService;

    public HeapDumpViewController(HeapDumpAnalyzerService analyzerService,
                                  LlmConfigService llmConfig,
                                  HeapDumpConfig config,
                                  PdfReportService pdfReportService,
                                  HeapHistoryAggregator aggregator,
                                  ComparisonHistoryService comparisonHistoryService,
                                  CoreDumpAnalyzerService coreDumpService,
                                  RagConfigService ragConfig,
                                  com.heapdump.analyzer.service.JvmHeapInfoService jvmHeapInfoService) {
        this.jvmHeapInfoService = jvmHeapInfoService;
        this.analyzerService = analyzerService;
        this.llmConfig = llmConfig;
        this.config = config;
        this.pdfReportService = pdfReportService;
        this.aggregator = aggregator;
        this.comparisonHistoryService = comparisonHistoryService;
        this.coreDumpService = coreDumpService;
        this.ragConfig = ragConfig;
    }

    // ── 메인 페이지 ──────────────────────────────────────────────

    @GetMapping("/")
    public String index(Model model) {
        populateDashboardModel(model);
        populateQueueModel(model);
        return "index";
    }

    /**
     * Analysis Queue 패널의 첫 화면 상태(2026-12-05). 예전에는 패널을 숨겨 두었다가 {@code /api/queue/status}
     * 응답 뒤에 띄워서, 새로고침할 때마다 빈 자리 → 패널(보라 점 깜빡임 → 초록)로 바뀌며 깜빡였다.
     * 같은 값을 서버가 먼저 그려 두면 JS 폴링은 같은 내용을 이어받기만 한다. 값 의미는 {@code getQueueStatus} 와 같다.
     * 부분 갱신 조각({@code /api/dashboard/fragments})에는 넣지 않는다 — 패널은 별도 5초 폴링이 갱신한다.
     */
    private void populateQueueModel(Model model) {
        String current = analyzerService.getCurrentAnalysisFilename();
        int size = analyzerService.getQueueSize();
        int waiting = Math.max(0, current != null ? size - 1 : size);
        model.addAttribute("queueCurrent", current);
        model.addAttribute("queueWaiting", waiting);
        model.addAttribute("queueIdle", current == null && size == 0);
    }

    /**
     * 대시보드 부분 갱신 조각(2026-09-26) — 페이지와 같은 템플릿의 {@code th:fragment} 6개(Recent Files·통계 카드·
     * 진행률·Detections·탐지 현황 총계·탐지 현황 블록)를 한 응답으로 돌려준다. {@code /js/live-refresh.js} 가
     * 설정 주기(Settings &gt; General '화면 자동 갱신 주기')로 받아 id 가 같은 영역만 갈아 끼운다.
     * Analysis Queue 패널은 대상이 아니다(별도 5초 폴링). ⚠ 경로는 {@code /api/} 접두 — 만료 시 401 JSON(함정 27).
     */
    @GetMapping(value = "/api/dashboard/fragments", produces = org.springframework.http.MediaType.TEXT_HTML_VALUE)
    public org.springframework.web.servlet.view.FragmentsRendering dashboardFragments(Model model) {
        populateDashboardModel(model);
        return org.springframework.web.servlet.view.FragmentsRendering.fragment("index :: dashRecentFiles")
                .fragment("index :: dashStats")
                .fragment("index :: dashProgress")
                .fragment("index :: dashDetections")
                .fragment("index :: dashDetectTotals")
                .fragment("index :: dashDetectKinds")
                .header("Cache-Control", "no-store")
                .build();
    }

    /** 대시보드 모델 — 페이지 렌더와 부분 갱신 조각이 같은 값을 본다. */
    private void populateDashboardModel(Model model) {
        List<HeapDumpFile> files = analyzerService.listFiles();
        // files = 힙 저장소 상위 5(대시보드 통계·빈 화면 판정용). Recent Files 목록은 아래 recentFiles(힙 + GC 로그)가 그린다
        model.addAttribute("files", files.size() > 5 ? files.subList(0, 5) : files);
        model.addAttribute("allFiles", files);
        model.addAttribute("fileCount", files.size());

        long totalBytes = files.stream()
            .mapToLong(f -> f.isCompressed() && f.getCompressedSize() > 0 ? f.getCompressedSize() : f.getSize())
            .sum();
        model.addAttribute("totalSize", FormatUtils.formatBytes(totalBytes));

        // 대시보드는 deleted 항목 항상 제외 (모든 계정)
        List<AnalysisHistoryItem> history = aggregator.buildHistory(files).stream()
            .filter(h -> !h.isFileDeleted())
            .collect(Collectors.toList());
        model.addAttribute("analyzedCount",
            history.stream().filter(h -> "SUCCESS".equals(h.getStatus())).count());

        long totalSuspects = history.stream()
            .filter(h -> "SUCCESS".equals(h.getStatus()))
            .mapToLong(AnalysisHistoryItem::getSuspectCount)
            .sum();
        model.addAttribute("totalSuspects", totalSuspects > 0 ? totalSuspects : null);

        Set<String> analyzedFiles = history.stream()
                .filter(h -> "SUCCESS".equals(h.getStatus()))
                .map(AnalysisHistoryItem::getFilename)
                .collect(Collectors.toSet());
        model.addAttribute("analyzedFiles", analyzedFiles);

        Set<String> errorFiles = history.stream()
                .filter(h -> "ERROR".equals(h.getStatus()))
                .map(AnalysisHistoryItem::getFilename)
                .collect(Collectors.toSet());
        model.addAttribute("errorFiles", errorFiles);

        int dashDays = analyzerService.getDashboardDetectDays();
        DetectionAggregate agg = aggregator.aggregateDetections(history, dashDays, 12);
        model.addAttribute("criticalCount", agg.getCriticalCount());
        model.addAttribute("highCount", agg.getHighCount());
        model.addAttribute("mediumCount", agg.getMediumCount());
        model.addAttribute("lowCount", agg.getLowCount());
        model.addAttribute("detectionItems", agg.getDetectionItems());
        model.addAttribute("hasDetections",
            agg.getCriticalCount() + agg.getHighCount() + agg.getMediumCount() + agg.getLowCount() > 0);

        model.addAttribute("dailyDetections", agg.getDailyDetections());
        model.addAttribute("serverSeries", agg.getServerSeries());
        model.addAttribute("dashboardDetectDays", dashDays);
        model.addAttribute("kpiTotal14d", agg.getTotal());
        model.addAttribute("kpiLast7d", agg.getLast7d());
        model.addAttribute("kpiPrev7d", agg.getPrev7d());
        model.addAttribute("kpiDelta7d", agg.getDelta7d());
        model.addAttribute("kpiPeakDay", agg.getPeakDay() != null ? agg.getPeakDay() : "-");
        model.addAttribute("kpiPeakCount", agg.getPeakCount());

        File dumpDir = new File(analyzerService.getHeapDumpDirectory());
        if (dumpDir.exists() && dumpDir.getTotalSpace() > 0) {
            long total = dumpDir.getTotalSpace();
            long usable = dumpDir.getUsableSpace();
            long used = total - usable;
            model.addAttribute("diskUsedPercent", Math.round(used * 100.0 / total));
            model.addAttribute("diskUsed", FormatUtils.formatBytes(used));
            model.addAttribute("diskTotal", FormatUtils.formatBytes(total));
        }

        model.addAttribute("matKeepUnreachable", analyzerService.isKeepUnreachableObjects());

        long maxUpload = analyzerService.getMaxUploadSizeBytes();
        model.addAttribute("maxUploadSizeBytes", maxUpload);
        model.addAttribute("maxUploadSizeGb", maxUpload / (1024L * 1024 * 1024));
        boolean allowAll = analyzerService.isAllowAllExtensions();
        model.addAttribute("allowAllExtensions", allowAll);

        if (allowAll) {
            Map<String, String> classifications = analyzerService.loadFileClassifications();
            Set<String> othersFiles = files.stream()
                .filter(f -> FileTypeRules.OTHERS.equals(FileTypeRules.heapDirType(f.getName(), true, classifications)))
                .map(HeapDumpFile::getName)
                .collect(Collectors.toSet());
            model.addAttribute("othersFiles", othersFiles);
        } else {
            model.addAttribute("othersFiles", java.util.Collections.emptySet());
        }

        // Recent Files — 힙 저장소 + GC 로그 저장소를 한 목록으로(2026-09-14). 상태는 각 저장소의 분석 이력을 본다.
        @SuppressWarnings("unchecked")
        Set<String> othersSet = (Set<String>) model.getAttribute("othersFiles");
        // 힙 분석 중(큐 대기 포함)은 서버가 먼저 ANALYZING 으로 그린다(2026-12-05) — 예전에는 일반 버튼을 그렸다가
        // 큐 폴링(applyInProgress)이 바꿔 끼워 새로고침·부분 갱신 때마다 버튼이 바뀌었다. 재분석 중인 SUCCESS 도 분석 중이 우선.
        Set<String> heapInProgress = new java.util.HashSet<>(analyzerService.getInProgressFilenames());
        List<RecentFileItem> heapItems = new ArrayList<>(files.size());
        for (HeapDumpFile f : files) {
            String st = heapInProgress.contains(f.getName()) ? "ANALYZING"
                    : analyzedFiles.contains(f.getName()) ? "SUCCESS" : errorFiles.contains(f.getName()) ? "ERROR" : "NOT_ANALYZED";
            heapItems.add(new RecentFileItem(f, RecentFileItem.KIND_HEAP, st, othersSet != null && othersSet.contains(f.getName())));
        }
        List<RecentFileItem> recent = RecentFileItem.merge(heapItems, buildGcLogRecentItems());
        // 표시 개수 — Settings > General 'Dashboard Recent Files 개수'(dashboard.history.max-display, 5|10|15|20)
        int recentLimit = analyzerService.getDashboardHistoryMaxDisplay();
        model.addAttribute("recentFiles", recent.size() > recentLimit ? recent.subList(0, recentLimit) : recent);
        model.addAttribute("recentCount", recent.size());
        model.addAttribute("recentLimit", recentLimit);
        // 탐지 현황 토글(코어덤프·GC 로그) — 실패해도 대시보드는 열린다(힙 탐지 현황은 위 aggregateDetections 그대로)
        try {
            model.addAttribute("detectKinds", alertBoardService != null ? alertBoardService.dashboardKinds() : null);
        } catch (Exception ex) {
            logger.warn("[Dashboard] 코어덤프·GC 로그 탐지 현황 조회 실패 — 토글의 두 탭이 비어 보인다: {}", ex.getMessage());
        }
        // Detections 차트 데이터 섬 — 조각 안 <script type="application/json"> 에 th:utext 로 실린다.
        // < > & 는 반드시 이스케이프(함정 51·S3-003 — 서버 시리즈 이름은 USER 가 정한다). 직렬화 실패는 차트만 비우고 대시보드는 연다.
        model.addAttribute("dailyDetectJson", toDataIsland(agg.getDailyDetections(), agg.getServerSeries()));
    }

    private static final tools.jackson.databind.json.JsonMapper DATA_ISLAND_MAPPER = tools.jackson.databind.json.JsonMapper.builder().build();

    /** {@code {daily:[…],series:[…]}} JSON — 데이터 섬용, {@code < > &} 이스케이프({@link com.heapdump.analyzer.util.JsonDataIsland}). */
    static String toDataIsland(Object daily, Object series) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("daily", daily != null ? daily : Collections.emptyList());
        m.put("series", series != null ? series : Collections.emptyList());
        try {
            return com.heapdump.analyzer.util.JsonDataIsland.escape(DATA_ISLAND_MAPPER.writeValueAsString(m));
        } catch (tools.jackson.core.JacksonException e) {
            logger.warn("[Dashboard] 탐지 차트 데이터 직렬화 실패 — 차트를 비운다: {}", e.getMessage());
            return "null";
        }
    }

    // ── 전체 파일 목록 ────────────────────────────────────────────

    @GetMapping("/files")
    public String filesPage(Model model, Authentication authentication) {
        boolean isAdmin = AuthUtil.isAdmin(authentication);
        List<HeapDumpFile> files = analyzerService.listFiles();
        List<AnalysisHistoryItem> history = aggregator.buildHistory(files);

        List<AnalysisHistoryItem> heapVisible = isAdmin ? history :
                history.stream().filter(h -> !h.isFileDeleted()).collect(Collectors.toList());

        // 코어 덤프 항목 병합
        List<AnalysisHistoryItem> coreItems = buildCoreDumpHistory(isAdmin);
        List<AnalysisHistoryItem> combined = new ArrayList<>(heapVisible);
        combined.addAll(coreItems);
        // GC 로그 항목 병합(2026-09-14) — fileType "gclog". 아래 분류 루프는 heapdump/coredump 만 건드리므로 영향 없음
        combined.addAll(buildGcLogHistory(isAdmin));
        // 스레드 덤프 항목 병합(2026-11-26) — fileType "threaddump"
        combined.addAll(buildThreadDumpHistory(isAdmin));
        // sosreport 항목 병합(2026-12-23) — fileType "sosreport"
        combined.addAll(buildSosReportHistory(isAdmin));

        // 확장자 없는 파일에 사용자 분류 적용 (allowAllExtensions=true 일 때만 유효)
        if (analyzerService.isAllowAllExtensions()) {
            Map<String, String> classifications = analyzerService.loadFileClassifications();
            // 규칙은 FileTypeRules 단일 출처 — 대시보드 Recent Files·현황판이 같은 판정을 쓴다
            for (AnalysisHistoryItem item : combined) {
                if ("coredump".equals(item.getFileType()) || "coreexec".equals(item.getFileType())) {
                    // 코어덤프 디렉터리 파일: exec/others 분류 적용 (core 분류는 무시)
                    String label = FileTypeRules.coreDirLabel(item.getFilename(), true, classifications);
                    if (label != null) item.setFileType(label);
                } else if ("heapdump".equals(item.getFileType())) {
                    // 힙덤프 디렉터리 파일: 명시적 분류 적용, 없으면 others
                    item.setFileType(FileTypeRules.heapDirType(item.getFilename(), true, classifications));
                }
            }
        }

        // 코어-실행파일 페어링 적용
        Map<String, String> coreExecPairings = analyzerService.loadCoreExecPairings();
        Map<String, AnalysisHistoryItem> execItemByName = combined.stream()
                .filter(h -> "exec".equals(h.getFileType()))
                .collect(Collectors.toMap(AnalysisHistoryItem::getFilename, h -> h, (a, b) -> a));
        Map<String, AnalysisHistoryItem> coreExecSubrowMap = new HashMap<>();
        for (AnalysisHistoryItem item : combined) {
            if ("core".equals(item.getFileType())) {
                String execName = coreExecPairings.get(item.getFilename());
                if (execName != null) {
                    item.setPairedExecFilename(execName);
                    AnalysisHistoryItem execItem = execItemByName.get(execName);
                    if (execItem != null) {
                        execItem.setPairedExec(true);
                        coreExecSubrowMap.put(item.getFilename(), execItem);
                    }
                }
            }
        }

        // coredump 타입 exec 서브row: 페어링 맵 우선, .exec 폴백
        SimpleDateFormat sdfExec = new SimpleDateFormat("yyyy-MM-dd HH:mm");
        File coreDumpDir = coreDumpService.dumpFilesDir();
        java.util.Set<String> pairedExecNames = new java.util.HashSet<>();
        for (AnalysisHistoryItem item : coreItems) {
            if ("coredump".equals(item.getFileType())) {
                String execName = coreDumpService.getExecFilename(item.getFilename());
                if (execName == null) {
                    item.setHasExec(false); // buildCoreDumpHistory의 레거시 판단을 명시적 해제로 덮어씀
                    continue;
                }
                item.setHasExec(true);
                item.setPairedExecFilename(execName);
                File execFile = new File(coreDumpDir, execName);
                if (!execFile.exists()) {
                    // 코어덤프 디렉터리에 없으면 힙덤프 디렉터리(exec 타입 업로드 위치) 확인
                    try {
                        File inHeap = analyzerService.getFile(execName);
                        if (inHeap != null && inHeap.exists()) execFile = inHeap;
                    } catch (Exception e) {
                        logger.debug("[CoreDump] 힙덤프 저장소에서 exec 조회 실패 ({}): {}", execName, e.toString());
                    }
                }
                if (execFile.exists()) {
                    AnalysisHistoryItem execItem = new AnalysisHistoryItem();
                    execItem.setFilename(execName);
                    execItem.setFileType("exec");
                    execItem.setSizeBytes(execFile.length());
                    execItem.setFormattedSize(FormatUtils.formatBytes(execFile.length()));
                    execItem.setFormattedDate(sdfExec.format(new Date(execFile.lastModified())));
                    execItem.setLastModified(execFile.lastModified());
                    execItem.setFileDeleted(false);
                    execItem.setStatus("NOT_ANALYZED");
                    coreExecSubrowMap.put(item.getFilename(), execItem);
                    pairedExecNames.add(execName);
                }
            }
        }
        // 페어링된 exec 파일(coreexec/coredump 타입)이 독립 행으로 중복 표시되지 않도록 마킹
        for (AnalysisHistoryItem item : coreItems) {
            if (pairedExecNames.contains(item.getFilename())) {
                item.setPairedExec(true);
            }
        }

        combined.sort(Comparator.comparingLong(AnalysisHistoryItem::getLastModified).reversed());

        // 페어링된 exec는 top-level에서 제외 (sub-row로만 표시)
        List<AnalysisHistoryItem> displayList = combined.stream()
                .filter(h -> !h.isPairedExec())
                .collect(Collectors.toList());

        // 출처 서버명 보강 — analysis_history.server_name 이 아직 없는 항목(코어/실행파일/미분석 힙덤프)은
        // SSH 전송 로그(DumpTransferLog)로 소급 조회해 "서버" 칼럼이 Local 로 뜨지 않도록 채운다.
        for (AnalysisHistoryItem item : displayList) {
            if (item.getServerName() == null || item.getServerName().isEmpty()) {
                item.setServerName(analyzerService.resolveServerNameByFilename(item.getFilename()));
            }
        }
        for (AnalysisHistoryItem execItem : coreExecSubrowMap.values()) {
            if (execItem.getServerName() == null || execItem.getServerName().isEmpty()) {
                execItem.setServerName(analyzerService.resolveServerNameByFilename(execItem.getFilename()));
            }
        }

        // exec 파일 목록 (분류 모달 드롭다운용)
        // 1) 아직 페어링되지 않은 exec/coreexec 파일
        // 2) 이미 페어링된 exec도 포함 — 현재 연결 상태를 모달에서 확인·변경할 수 있어야 함
        java.util.LinkedHashSet<String> execFilenameSet = new java.util.LinkedHashSet<>();
        combined.stream()
                .filter(h -> ("exec".equals(h.getFileType()) || "coreexec".equals(h.getFileType()))
                        && !h.isPairedExec())
                .map(AnalysisHistoryItem::getFilename)
                .sorted()
                .forEach(execFilenameSet::add);
        displayList.stream()
                .filter(h -> h.getPairedExecFilename() != null && !h.getPairedExecFilename().isEmpty())
                .map(AnalysisHistoryItem::getPairedExecFilename)
                .forEach(execFilenameSet::add);
        List<String> execFilenames = new ArrayList<>(execFilenameSet);
        java.util.Collections.sort(execFilenames);
        model.addAttribute("execFilenames", execFilenames);
        model.addAttribute("coreExecSubrowMap", coreExecSubrowMap);

        model.addAttribute("analysisHistory", displayList);
        model.addAttribute("isAdmin", isAdmin);
        model.addAttribute("fileCount", files.size());
        model.addAttribute("coreDumpCount", coreItems.stream().filter(h -> !h.isFileDeleted()).count());

        // 필터 드롭다운 서버명 — 힙덤프뿐 아니라 코어/실행파일까지 포함(보강된 displayList 기준)
        List<String> serverNames = displayList.stream()
                .filter(h -> !h.isFileDeleted())
                .map(AnalysisHistoryItem::getServerName)
                .filter(n -> n != null && !n.isEmpty())
                .distinct()
                .sorted()
                .collect(Collectors.toList());
        model.addAttribute("serverNames", serverNames);

        long originalBytes = files.stream().mapToLong(HeapDumpFile::getSize).sum();
        long diskBytes = files.stream()
            .mapToLong(f -> f.isCompressed() && f.getCompressedSize() > 0 ? f.getCompressedSize() : f.getSize())
            .sum();
        model.addAttribute("totalSize", FormatUtils.formatBytes(originalBytes));
        model.addAttribute("diskSize", FormatUtils.formatBytes(diskBytes));
        model.addAttribute("hasCompressed", originalBytes != diskBytes);

        long analyzedCount = combined.stream()
            .filter(h -> "SUCCESS".equals(h.getStatus())).count();
        model.addAttribute("analyzedCount", analyzedCount);

        long maxUpload = analyzerService.getMaxUploadSizeBytes();
        model.addAttribute("maxUploadSizeBytes", maxUpload);
        model.addAttribute("maxUploadSizeGb", maxUpload / (1024L * 1024 * 1024));
        model.addAttribute("allowAllExtensions", analyzerService.isAllowAllExtensions());

        return "files";
    }

    /** GC 로그 저장소 파일 + 이력 → Files 행(fileType=gclog). 디스크에만 있는 파일도 listExistingFiles 가 등록해 준다. */
    /** 대시보드 Recent Files 용 GC 로그 저장소 파일(디스크에 있는 것만). 실패는 WARN 후 빈 목록 — 대시보드 전체를 깨뜨리지 않는다. */
    private List<RecentFileItem> buildGcLogRecentItems() {
        List<RecentFileItem> out = new ArrayList<>();
        if (gcLogAnalyzerService == null) return out;
        try {
            for (com.heapdump.analyzer.model.entity.GcLogAnalysisEntity e : gcLogAnalyzerService.listExistingFiles()) {
                File f = gcLogAnalyzerService.fileOf(e.getFilename());
                if (!f.isFile()) continue;
                // 이어 붙인 묶음의 구성 파일은 대표 한 줄로만 보인다 — 안 그러면 대시보드 5행 / GC 목록 1행으로 어긋난다.
                // (현황판 AlertBoardService 가 part_of 를 건너뛰는 것과 같은 규약. Files 페이지는 파일 관리 화면이라 전부 남긴다.)
                if (e.getPartOf() != null) continue;
                String st = gcLogAnalyzerService.isAnalyzing(e.getFilename())
                        ? com.heapdump.analyzer.model.entity.GcLogAnalysisEntity.STATUS_ANALYZING : e.getStatus();
                // 압축 표기(GZ 원본→압축)는 힙 전용 — GC 로그 .gz 는 원본 크기를 모르므로 디스크 크기만 보인다
                HeapDumpFile hf = new HeapDumpFile(f.getName(), f.getAbsolutePath(), f.length(), f.lastModified(), false, f.length(), 0L);
                out.add(new RecentFileItem(hf, RecentFileItem.KIND_GCLOG, st, false));
            }
        } catch (Exception ex) {
            logger.warn("[Dashboard] GC 로그 목록 병합 실패 — Recent Files 에 GC 로그가 빠진다: {}", ex.getMessage());
        }
        return out;
    }

    private List<AnalysisHistoryItem> buildGcLogHistory(boolean isAdmin) {
        List<AnalysisHistoryItem> result = new ArrayList<>();
        if (gcLogAnalyzerService == null) return result;
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm");
        try {
            gcLogAnalyzerService.listExistingFiles();   // 디스크 ↔ 이력 동기화(미등록 파일 등록·사라진 파일 fileDeleted 표시)
            for (com.heapdump.analyzer.model.entity.GcLogAnalysisEntity e : gcLogAnalyzerService.history()) {
                File f = gcLogAnalyzerService.fileOf(e.getFilename());
                boolean deleted = e.isFileDeleted() || !f.isFile();
                if (!isAdmin && deleted) continue;
                AnalysisHistoryItem item = new AnalysisHistoryItem();
                item.setFileType("gclog");
                item.setId(e.getId());
                item.setFilename(e.getFilename());
                item.setStatus(e.getStatus());
                item.setFileDeleted(deleted);
                item.setServerName(e.getServerName());
                // 이어 붙인 묶음 — Files 목록도 대표 행 + 접힌 구성 파일(서랍)로 보인다.
                // ⚠ 여기서 구성 파일을 빼지 말 것: Files 는 파일 관리 화면이라 어떤 파일도 사라지면 안 된다.
                item.setPartOf(e.getPartOf());
                item.setMemberCount(e.getMemberCount());
                if (e.getAnalysisTimeMs() != null) item.setAnalysisTime(e.getAnalysisTimeMs());
                if (!deleted) {
                    item.setSizeBytes(f.length());
                    item.setOriginalSizeBytes(f.length());
                    item.setFormattedSize(FormatUtils.formatBytes(f.length()));
                    item.setFormattedDate(sdf.format(new Date(f.lastModified())));
                    item.setLastModified(f.lastModified());
                } else {
                    long fb = e.getFileSize() != null ? e.getFileSize() : 0;
                    item.setSizeBytes(fb);
                    item.setFormattedSize(fb > 0 ? FormatUtils.formatBytes(fb) : "-");
                    if (e.getCreatedAt() != null) {
                        item.setFormattedDate(e.getCreatedAt().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")));
                        item.setLastModified(e.getCreatedAt().atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli());
                    }
                }
                result.add(item);
            }
        } catch (Exception ex) {
            logger.warn("[Files] GC 로그 목록 병합 실패 — GC Log 탭이 비어 보인다: {}", ex.getMessage());
        }
        return result;
    }

    private List<AnalysisHistoryItem> buildThreadDumpHistory(boolean isAdmin) {
        List<AnalysisHistoryItem> result = new ArrayList<>();
        if (threadDumpAnalyzerService == null) return result;
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm");
        try {
            threadDumpAnalyzerService.syncWithDisk();   // 디스크 ↔ 기록 동기화(미등록 파일 등록·사라진 파일 fileDeleted 표시)
            for (com.heapdump.analyzer.model.entity.ThreadDumpAnalysisEntity e : threadDumpAnalyzerService.history()) {
                File f = threadDumpAnalyzerService.fileOf(e.getFilename());
                boolean deleted = e.isFileDeleted() || !f.isFile();
                if (!isAdmin && deleted) continue;
                AnalysisHistoryItem item = new AnalysisHistoryItem();
                item.setFileType("threaddump");
                item.setId(e.getId());
                item.setFilename(e.getFilename());
                item.setStatus(e.getStatus());
                item.setFileDeleted(deleted);
                item.setServerName(e.getServerName());
                // 이어 붙인 묶음(2026-12-03) — GC 로그와 같이 대표 행 + 접힌 구성 파일(서랍). 구성 파일을 목록에서 빼지 않는다(파일 관리 화면).
                item.setPartOf(e.getPartOf());
                item.setMemberCount(e.getMemberCount());
                if (e.getAnalysisTimeMs() != null) item.setAnalysisTime(e.getAnalysisTimeMs());
                if (!deleted) {
                    item.setSizeBytes(f.length());
                    item.setOriginalSizeBytes(f.length());
                    item.setFormattedSize(FormatUtils.formatBytes(f.length()));
                    item.setFormattedDate(sdf.format(new Date(f.lastModified())));
                    item.setLastModified(f.lastModified());
                } else {
                    long fb = e.getFileSize() != null ? e.getFileSize() : 0;
                    item.setSizeBytes(fb);
                    item.setFormattedSize(fb > 0 ? FormatUtils.formatBytes(fb) : "-");
                    if (e.getCreatedAt() != null) {
                        item.setFormattedDate(e.getCreatedAt().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")));
                        item.setLastModified(e.getCreatedAt().atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli());
                    }
                }
                result.add(item);
            }
        } catch (Exception ex) {
            logger.warn("[Files] 스레드 덤프 목록 병합 실패 — 스레드 덤프 탭이 비어 보인다: {}", ex.getMessage());
        }
        return result;
    }

    /** sosreport 저장소 파일 + 기록 → Files 행(fileType=sosreport). 디스크에 직접 둔 파일도 {@code syncWithDisk} 가 등록해 준다. */
    private List<AnalysisHistoryItem> buildSosReportHistory(boolean isAdmin) {
        List<AnalysisHistoryItem> result = new ArrayList<>();
        if (sosReportAnalyzerService == null) return result;
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm");
        try {
            for (com.heapdump.analyzer.model.entity.SosReportAnalysisEntity e : sosReportAnalyzerService.syncWithDisk()) {
                File f = sosReportAnalyzerService.fileOf(e.getFilename());
                boolean deleted = e.isFileDeleted() || !f.isFile();
                if (!isAdmin && deleted) continue;
                AnalysisHistoryItem item = new AnalysisHistoryItem();
                item.setFileType("sosreport");
                item.setId(e.getId());
                item.setFilename(e.getFilename());
                item.setStatus(e.getStatus());
                item.setFileDeleted(deleted);
                item.setServerName(e.getSourceServer());
                if (e.getAnalysisTimeMs() != null) item.setAnalysisTime(e.getAnalysisTimeMs());
                if (!deleted) {
                    item.setSizeBytes(f.length());
                    item.setOriginalSizeBytes(f.length());
                    item.setFormattedSize(FormatUtils.formatBytes(f.length()));
                    item.setFormattedDate(sdf.format(new Date(f.lastModified())));
                    item.setLastModified(f.lastModified());
                } else {
                    long fb = e.getFileSize() != null ? e.getFileSize() : 0;
                    item.setSizeBytes(fb);
                    item.setFormattedSize(fb > 0 ? FormatUtils.formatBytes(fb) : "-");
                    if (e.getCreatedAt() != null) {
                        item.setFormattedDate(e.getCreatedAt().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")));
                        item.setLastModified(e.getCreatedAt().atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli());
                    }
                }
                result.add(item);
            }
        } catch (Exception ex) {
            logger.warn("[Files] sosreport 목록 병합 실패 — sosreport 탭이 비어 보인다: {}", ex.getMessage());
        }
        return result;
    }

    private List<AnalysisHistoryItem> buildCoreDumpHistory(boolean isAdmin) {
        List<AnalysisHistoryItem> result = new ArrayList<>();
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm");
        List<CoreDumpAnalysisEntity> entities = coreDumpService.getHistory();
        Set<String> processedNames = new HashSet<>();

        File dumpDir = coreDumpService.dumpFilesDir();

        for (CoreDumpAnalysisEntity e : entities) {
            boolean deleted = Boolean.TRUE.equals(e.getFileDeleted());
            if (!isAdmin && deleted) continue;

            AnalysisHistoryItem item = new AnalysisHistoryItem();
            item.setFileType("coredump");
            item.setFromCoreDir(true);
            item.setId(e.getId());
            item.setFilename(e.getFilename());
            item.setStatus(e.getStatus());
            item.setFileDeleted(deleted);
            if (e.getAnalysisTimeMs() != null) item.setAnalysisTime(e.getAnalysisTimeMs());

            File f = new File(dumpDir, e.getFilename());
            if (f.exists()) {
                item.setFormattedSize(FormatUtils.formatBytes(f.length()));
                item.setSizeBytes(f.length());
                item.setFormattedDate(sdf.format(new Date(f.lastModified())));
                item.setLastModified(f.lastModified());
            } else {
                item.setFileDeleted(true);
                long fb = e.getFileSize() != null ? e.getFileSize() : 0;
                item.setFormattedSize(fb > 0 ? FormatUtils.formatBytes(fb) : "-");
                item.setSizeBytes(fb);
                if (e.getCreatedAt() != null) {
                    item.setFormattedDate(e.getCreatedAt().format(
                            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")));
                    item.setLastModified(e.getCreatedAt()
                            .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli());
                }
            }
            item.setHasExec(new File(dumpDir, e.getFilename() + ".exec").exists());
            processedNames.add(e.getFilename());
            result.add(item);
        }

        // DB 미등록 파일 (dumpfiles/ 직접 접근)
        // 현재 활성 페어링의 exec 파일명 — 코어파일 서브row로만 표시해야 하므로 독립 행 제외
        Set<String> pairedExecNamesForHistory = new HashSet<>(
                analyzerService.loadCoreExecPairings().values().stream()
                        .filter(v -> v != null && !v.isEmpty())
                        .collect(Collectors.toSet()));
        File[] files = dumpDir.listFiles();
        if (files != null) {
            for (File f : files) {
                String name = f.getName();
                if (name.startsWith(".") || !f.isFile()) continue;
                if (processedNames.contains(name)) continue;
                if (pairedExecNamesForHistory.contains(name)) continue; // 페어링된 exec는 sub-item으로만 표시
                AnalysisHistoryItem item = new AnalysisHistoryItem();
                item.setFromCoreDir(true);
                if (name.endsWith(".exec")) {
                    // 실행파일 — 코어덤프 탭 내 별도 표시 (레거시 .exec 파일)
                    item.setFileType("coreexec");
                } else {
                    item.setFileType("coredump");
                    item.setHasExec(new File(dumpDir, name + ".exec").exists());
                }
                item.setFilename(name);
                item.setStatus("NOT_ANALYZED");
                item.setFileDeleted(false);
                item.setFormattedSize(FormatUtils.formatBytes(f.length()));
                item.setSizeBytes(f.length());
                item.setFormattedDate(sdf.format(new Date(f.lastModified())));
                item.setLastModified(f.lastModified());
                result.add(item);
            }
        }
        return result;
    }

    // ── 분석 이력 페이지 ─────────────────────────────────────────

    @GetMapping("/history")
    public String historyPage(Model model, Authentication authentication) {
        boolean isAdmin = AuthUtil.isAdmin(authentication);
        List<HeapDumpFile> files = analyzerService.listFiles();
        List<AnalysisHistoryItem> history = aggregator.buildHistory(files);

        List<AnalysisHistoryItem> analysisOnly = history.stream()
            .filter(h -> "SUCCESS".equals(h.getStatus()) || "ERROR".equals(h.getStatus()))
            .filter(h -> isAdmin || !h.isFileDeleted())
            .collect(Collectors.toList());
        model.addAttribute("analysisHistory", analysisOnly);
        model.addAttribute("isAdmin", isAdmin);

        long successCount = analysisOnly.stream()
            .filter(h -> "SUCCESS".equals(h.getStatus())).count();
        long errorCount = analysisOnly.stream()
            .filter(h -> "ERROR".equals(h.getStatus())).count();
        long deletedCount = analysisOnly.stream()
            .filter(AnalysisHistoryItem::isFileDeleted).count();
        model.addAttribute("totalCount", analysisOnly.size());
        model.addAttribute("successCount", successCount);
        model.addAttribute("errorCount", errorCount);
        model.addAttribute("deletedCount", deletedCount);

        DetectionAggregate detectAgg = aggregator.aggregateDetections(analysisOnly, 14, 12);
        model.addAttribute("detectInitDays", 14);
        model.addAttribute("detectInitGroup", "server");
        model.addAttribute("detectLabels", detectAgg.getLabels());
        model.addAttribute("detectServerSeries", detectAgg.getServerSeries());
        model.addAttribute("detectSeveritySeries", detectAgg.getSeveritySeries());
        model.addAttribute("detectKpiTotal", detectAgg.getTotal());
        model.addAttribute("detectKpiLast7d", detectAgg.getLast7d());
        model.addAttribute("detectKpiPrev7d", detectAgg.getPrev7d());
        model.addAttribute("detectKpiDelta7d", detectAgg.getDelta7d());
        model.addAttribute("detectKpiPeakDay",
            detectAgg.getPeakDay() != null ? detectAgg.getPeakDay() : "-");
        model.addAttribute("detectKpiPeakCount", detectAgg.getPeakCount());
        model.addAttribute("detectRecent",
            detectAgg.getRecent() != null ? detectAgg.getRecent() : Collections.emptyList());

        return "history";
    }

    // ── 설정 페이지 ─────────────────────────────────────────────

    @GetMapping("/settings")
    public String settingsPage(Model model, Authentication authentication) {
        model.addAttribute("matKeepUnreachable", analyzerService.isKeepUnreachableObjects());
        model.addAttribute("compressAfterAnalysis", analyzerService.isCompressAfterAnalysis());
        model.addAttribute("isAdmin", AuthUtil.isAdmin(authentication));
        // 2차인증 / 비밀번호 만료 설정은 Accounts(/admin/users) '설정' 탭으로 이동됨
        return "settings";
    }

    @GetMapping("/settings/llm")
    public String llmSettingsPage(Model model, Authentication authentication) {
        model.addAttribute("isAdmin", AuthUtil.isAdmin(authentication));
        return "llm-settings";
    }

    @GetMapping("/settings/rag")
    public String ragSettingsPage(Model model, Authentication authentication) {
        model.addAttribute("isAdmin", AuthUtil.isAdmin(authentication));
        // RAG OFF 면 설정 카드가 잠긴 채로 렌더돼야 한다 — JS 로만 잠그면 /api/settings/rag
        // 응답이 올 때까지 편집 가능한 화면이 잠깐 보인다.
        model.addAttribute("ragEnabled", ragConfig.isRagEnabled());
        return "rag-settings";
    }

    // ── 히스토리 삭제 (form POST → redirect) ─────────────────────

    @PostMapping("/history/delete/{filename:.+}")
    public String deleteHistory(@PathVariable String filename,
                                @RequestParam(value = "deleteHeapDump", defaultValue = "false") boolean deleteHeapDump,
                                @RequestParam(value = "deleteAiChat", defaultValue = "false") boolean deleteAiChat,
                                @RequestHeader(value = "Referer", required = false) String referer,
                                RedirectAttributes redirectAttributes,
                                Authentication authentication) {
        filename = FilenameValidator.validate(filename);
        String who = AuthUtil.who(authentication);
        boolean admin = AuthUtil.isAdmin(authentication);
        logger.info("[DeleteHistory] Request received: filename={}, deleteHeapDump={}, deleteAiChat={}, by={}", filename, deleteHeapDump, deleteAiChat, who);
        // 덤프가 이미 지워진 기록의 영구 삭제는 ADMIN 만 — 화면('기록 영구 삭제 (관리자)')과 같은 기준(보안 조치 S2-001)
        if (!admin && !analyzerService.isDumpFilePresent(filename)) {
            logger.warn("[DeleteHistory] action=purge-record DENIED file={} reason=not-admin by={}", filename, who);
            redirectAttributes.addFlashAttribute("error", "이미 삭제된 파일의 분석 기록은 관리자만 지울 수 있습니다.");
            return (referer != null && referer.contains("/files")) ? "redirect:/files" : "redirect:/history";
        }
        try {
            // AI 채팅은 사용자별 비공개 — USER 는 본인 채팅만, ADMIN 은 모든 사용자 채팅을 지운다(보안 조치 S2-004)
            analyzerService.deleteHistory(filename, deleteHeapDump, deleteAiChat,
                    admin ? null : (authentication != null ? authentication.getName() : ""));
            logger.info("[DeleteHistory] Success: {} (deleteHeapDump={}, by={})", filename, deleteHeapDump, who);
            redirectAttributes.addFlashAttribute("success", "히스토리 삭제 완료: " + filename);
        } catch (Exception e) {
            logger.error("[DeleteHistory] Failed for '{}' by={}: {}", filename, who, e.getMessage());
            redirectAttributes.addFlashAttribute("error", PublicErrors.text(logger, "히스토리 삭제 실패", e));
        }
        if (referer != null && referer.contains("/files")) {
            return "redirect:/files";
        }
        return "redirect:/history";
    }

    // ── 파일 업로드 (form POST → redirect) ──────────────────────

    @PostMapping("/upload")
    public String uploadFile(@RequestParam("file") MultipartFile file,
                             RedirectAttributes redirectAttributes,
                             Authentication authentication) {
        String originalName = file.getOriginalFilename();
        String who = AuthUtil.who(authentication);
        logger.info("[Upload] Request received: filename={}, size={}, by={}", AuthUtil.logSafe(originalName), FormatUtils.formatBytes(file.getSize()), who);

        try {
            if (file.isEmpty()) {
                logger.warn("[Upload] Rejected: empty file submitted, by={}", who);
                redirectAttributes.addFlashAttribute("error", "Please select a file to upload");
                return "redirect:/";
            }
            String filename = analyzerService.uploadFile(file);
            String uploadedBy = authentication != null ? authentication.getName() : null;
            analyzerService.saveUploadRecord(filename, file.getSize(), uploadedBy);
            logger.info("[Upload] Success: {} (by={})", filename, who);
            String successMsg = "Uploaded: " + filename + " (" + FormatUtils.formatBytes(file.getSize()) + ")";
            redirectAttributes.addFlashAttribute("success", successMsg);

            // 디스크 사용량 경고
            try {
                File dumpDir = new File(analyzerService.getHeapDumpDirectory());
                long totalSpace = dumpDir.getTotalSpace();
                long usableSpace = dumpDir.getUsableSpace();
                if (totalSpace > 0) {
                    double usagePercent = (double) (totalSpace - usableSpace) / totalSpace * 100;
                    if (usagePercent >= config.getDiskWarningUsagePercent()) {
                        logger.warn("[Upload] Disk usage warning: {}%", String.format("%.1f", usagePercent));
                        redirectAttributes.addFlashAttribute("warning",
                                String.format("디스크 사용량이 %.1f%%입니다. 불필요한 파일을 삭제해 주세요.", usagePercent));
                    }
                }
            } catch (Exception ex) {
                logger.debug("[Upload] Failed to check disk usage", ex);
            }
        } catch (IllegalArgumentException e) {
            logger.warn("[Upload] Validation failed for '{}' by={}: {}", AuthUtil.logSafe(originalName), who, e.getMessage());
            redirectAttributes.addFlashAttribute("error", e.getMessage());
        } catch (IOException e) {
            logger.error("[Upload] IO error for '{}' by={}: {}", AuthUtil.logSafe(originalName), who, e.getMessage(), e);
            redirectAttributes.addFlashAttribute("error", PublicErrors.text(logger, "Upload failed", e));
        }
        return "redirect:/";
    }

    // ── 분석 진행 화면 ───────────────────────────────────────────

    @GetMapping("/analyze/{filename:.+}")
    public String analyzeProgress(@PathVariable String filename, Model model) {
        filename = FilenameValidator.validate(filename);
        HeapAnalysisResult cached = analyzerService.getCachedResult(filename);
        if (cached != null && cached.getAnalysisStatus() == HeapAnalysisResult.AnalysisStatus.SUCCESS) {
            logger.info("Cache hit for {}, redirecting to result", filename);
            return "redirect:/analyze/result/" + HttpHeaderValues.pathSegment(filename);
        }
        model.addAttribute("filename", filename);
        return "progress";
    }

    // ── 재분석 (form POST → redirect) ──────────────────────────

    @PostMapping("/analyze/rerun/{filename:.+}")
    public String rerunAnalysis(@PathVariable String filename, RedirectAttributes redirectAttributes,
                                Authentication authentication) {
        filename = FilenameValidator.validate(filename);
        String who = AuthUtil.who(authentication);

        File sourceFile = new File(config.getDumpFilesDirectory(), filename);
        File gzFile = new File(config.getDumpFilesDirectory(), filename + ".gz");
        File legacyFile = new File(config.getHeapDumpDirectory(), filename);
        if (!sourceFile.exists() && !gzFile.exists() && !legacyFile.exists()) {
            logger.warn("[Rerun] Dump file not found: {}. Preserving existing analysis data. by={}", filename, who);
            redirectAttributes.addFlashAttribute("rerunError",
                    "덤프 파일이 존재하지 않아 재분석할 수 없습니다. 기존 분석 결과는 유지됩니다.");
            return "redirect:/analyze/result/" + HttpHeaderValues.pathSegment(filename);
        }

        analyzerService.clearCache(filename);
        logger.info("[Rerun] action=reanalyze file={} — cache cleared, restarting by={}", filename, who);
        return "redirect:/analyze/" + HttpHeaderValues.pathSegment(filename);
    }

    // ── 분석 결과 화면 ───────────────────────────────────────────

    @GetMapping("/analyze/result/{filename:.+}")
    public String analyzeResult(@PathVariable String filename, Model model) {
        filename = FilenameValidator.validate(filename);
        HeapAnalysisResult result = analyzerService.getCachedResult(filename);
        if (result == null) return "redirect:/analyze/" + HttpHeaderValues.pathSegment(filename);

        if (result.getAnalysisStatus() == HeapAnalysisResult.AnalysisStatus.ERROR) {
            model.addAttribute("error", result.getErrorMessage());
            model.addAttribute("filename", filename);
            model.addAttribute("matLog",
                    aggregator.truncateLog(result.getMatLog(), config.getMatLogMaxDisplayChars()));
            model.addAttribute("hasHeapData", false);
            model.addAttribute("matLogTotalLen",
                    result.getMatLog() != null ? result.getMatLog().length() : 0);
            model.addAttribute("errorDate",
                    new SimpleDateFormat("yyyy-MM-dd HH:mm:ss")
                            .format(new Date(result.getLastModified())));
            model.addAttribute("errorAnalysisTime", result.getAnalysisTime());
            model.addAttribute("errorFileSize", FormatUtils.formatBytes(result.getFileSize()));
            return "analyze";
        }

        String formattedDate = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss")
                .format(new Date(result.getLastModified()));
        model.addAttribute("formattedDate", formattedDate);
        model.addAttribute("result", result);

        boolean hasHeapData = result.getTotalHeapSize() > 0 || result.getUsedHeapSize() > 0;
        model.addAttribute("hasHeapData", hasHeapData);

        List<String> topObjNames  = new ArrayList<>();
        List<Long>   topObjSizes  = new ArrayList<>();
        List<Long>   topObjCounts = new ArrayList<>();
        List<Double> topObjPcts   = new ArrayList<>();

        if (result.getTopMemoryObjects() != null) {
            result.getTopMemoryObjects().stream().limit(config.getTopObjectsMaxDisplay()).forEach(o -> {
                topObjNames .add(o.getClassName()    != null ? o.getClassName() : "");
                topObjSizes .add(o.getTotalSize());
                topObjCounts.add(o.getObjectCount());
                topObjPcts  .add(o.getPercentOfHeap());
            });
        }
        model.addAttribute("topObjNames",  topObjNames);
        model.addAttribute("topObjSizes",  topObjSizes);
        model.addAttribute("topObjCounts", topObjCounts);
        model.addAttribute("topObjPcts",   topObjPcts);
        model.addAttribute("matLogTotalLen",
                result.getMatLog() != null ? result.getMatLog().length() : 0);

        model.addAttribute("hasHistogram", result.getHistogramHtml() != null && !result.getHistogramHtml().isEmpty());
        model.addAttribute("hasThreadOverview", result.getThreadOverviewHtml() != null && !result.getThreadOverviewHtml().isEmpty());
        model.addAttribute("hasThreadStacks", result.getThreadStacksText() != null && !result.getThreadStacksText().isEmpty());

        model.addAttribute("histogramEntries", result.getHistogramEntries());
        model.addAttribute("threadInfos", result.getThreadInfos());
        model.addAttribute("totalHistogramClasses", result.getTotalHistogramClasses());
        model.addAttribute("threadCount", result.getThreadInfos() != null ? result.getThreadInfos().size() : 0);

        List<String> threadStacks = new ArrayList<>();
        if (result.getThreadInfos() != null) {
            for (com.heapdump.analyzer.model.ThreadInfo ti : result.getThreadInfos()) {
                threadStacks.add(ti.getStackTrace() != null ? ti.getStackTrace() : "");
            }
        }
        model.addAttribute("threadStacks", threadStacks);

        // OOM 감지 요약 (Thread Overview 배너용)
        int oomCount = 0;
        List<String> oomSamples = new ArrayList<>();
        List<Integer> oomIndices = new ArrayList<>();
        String oomFirstType = null;
        if (result.getThreadInfos() != null) {
            int idx = 0;
            for (com.heapdump.analyzer.model.ThreadInfo ti : result.getThreadInfos()) {
                if (ti.isOom()) {
                    oomCount++;
                    if (oomSamples.size() < 3) {
                        oomSamples.add(ti.getName() != null ? ti.getName() : ("Thread #" + idx));
                        oomIndices.add(idx);
                    }
                    if (oomFirstType == null && ti.getOomType() != null) {
                        oomFirstType = ti.getOomType();
                    }
                }
                idx++;
            }
        }
        model.addAttribute("oomThreadCount", oomCount);
        model.addAttribute("oomThreadSamples", oomSamples);
        model.addAttribute("oomThreadIndices", oomIndices);
        model.addAttribute("oomFirstType", oomFirstType);
        // OOM 종류 → 한국어 라벨/원인/권장조치 (Overview 진단 카드용). oomFirstType 은 exact heap 메시지 또는 "표준메시지 (추정)" 형태 — classifyMessage 가 양쪽 모두 contains 매칭.
        if (oomCount > 0) {
            com.heapdump.analyzer.util.OomDetector.OomKind oomKind =
                    com.heapdump.analyzer.util.OomDetector.classifyMessage(oomFirstType);
            model.addAttribute("oomKindLabel", oomKind.koLabel());
            model.addAttribute("oomCause", oomKind.cause());
            model.addAttribute("oomRecommendation", oomKind.recommendation());
        }

        // 미들웨어(WAS) 벤더 추정 — 히스토그램 클래스 prefix 기반 (대표 1개)
        com.heapdump.analyzer.util.MiddlewareDetector.Result mw =
                com.heapdump.analyzer.util.MiddlewareDetector.detect(
                        result.getHistogramEntries(), result.getThreadInfos(),
                        result.getSystemProperties());
        if (mw.detected()) {
            model.addAttribute("middlewareVendor", mw.displayName());
            model.addAttribute("middlewareCategory", mw.category());
            model.addAttribute("middlewareVersion", mw.version); // null 가능 (버전 미추출)
        }

        // System Properties 탭 — 전체 프로퍼티 표(검색 가능) + 배지용 JDK 버전
        model.addAttribute("systemProperties", result.getSystemProperties());
        model.addAttribute("hasSystemProperties", result.hasSystemProperties());
        model.addAttribute("jdkVersion", result.getJdkVersion()); // null 가능

        // 덤프 출처 호스트명 — SSH 전송 시 자동 기록(server_name), 수동 업로드는 빈 값(편집 가능)
        model.addAttribute("hostname", analyzerService.getAnalysisServerName(filename));

        // JVM 힙 설정(-Xms/-Xmx) — 원격 전송 시 자동 수집 + 수동/후보 선택/재수집 (2026-09-11). 빈 뷰도 Map 이라 null 가드 불필요.
        model.addAttribute("jvmHeap", jvmHeapInfoService.view(filename,
                result.getTotalHeapSize() > 0 ? result.getTotalHeapSize() : null));

        // GC 로그 연결 상태(2026-09-14) — 항상 Map(matched/candidates/count/hasMatch). 칩 + 'gc-log' 패널이 읽는다.
        model.addAttribute("gcLog", gcLogMatchService != null ? gcLogMatchService.viewForDump(filename)
                : java.util.Map.of("matched", java.util.List.of(), "candidates", java.util.List.of(), "count", 0, "candidateCount", 0, "hasMatch", false));

        // 스레드 덤프 연계(2.7.1) — 이 힙 덤프에 사용자가 연결한 스레드 덤프. 칩이 읽는다(스레드 분석 요약은 JS 가 따로 받는다)
        java.util.List<java.util.Map<String, Object>> tdLinks = java.util.List.of();
        if (threadDumpAnalyzerService != null) {
            try {
                tdLinks = threadDumpAnalyzerService.linkedToHeap(filename);
            } catch (RuntimeException e) {
                logger.warn("[ThreadDump] action=linked-to-heap-failed heap={} — {}", filename, e.toString());
            }
        }
        model.addAttribute("threadDumpLinks", tdLinks);
        model.addAttribute("threadDumpEnabled", threadDumpAnalyzerService != null);

        // Instance/Domain — System Properties 자동 식별 + 수동 편집.
        // Instance 는 jeus.server.name → weblogic.Name(WasInstanceName), Domain 은 jeus.domain.name.
        // 수동 편집값이 있으면 우선, 없으면 자동 식별값으로 폴백. 둘 다 없으면 빈 값(미지정, 편집 가능).
        java.util.Map<String, String> sysProps = result.getSystemProperties();
        WasInstanceName.Auto instanceAuto = WasInstanceName.resolve(sysProps);
        String jeusInstanceAuto = instanceAuto.value();
        String jeusDomainAuto = sysProps != null && sysProps.get("jeus.domain.name") != null
                ? sysProps.get("jeus.domain.name").trim() : "";
        String jeusInstanceManual = analyzerService.getAnalysisJeusInstance(filename);
        String jeusDomainManual = analyzerService.getAnalysisJeusDomain(filename);
        model.addAttribute("jeusInstanceAuto", jeusInstanceAuto);
        model.addAttribute("jeusInstanceAutoKey", instanceAuto.key()); // 칩 툴팁의 출처 표기, 미식별이면 null
        model.addAttribute("jeusDomainAuto", jeusDomainAuto);
        model.addAttribute("jeusInstance", !jeusInstanceManual.isEmpty() ? jeusInstanceManual : jeusInstanceAuto);
        model.addAttribute("jeusDomain", !jeusDomainManual.isEmpty() ? jeusDomainManual : jeusDomainAuto);

        model.addAttribute("hasOverviewZip", analyzerService.hasReportZip(filename, "overview"));
        model.addAttribute("hasTopComponentsZip", analyzerService.hasReportZip(filename, "top_components"));
        model.addAttribute("hasSuspectsZip", analyzerService.hasReportZip(filename, "suspects"));
        model.addAttribute("hasDominatorTreeZip", analyzerService.hasReportZip(filename, "dominator_tree"));

        boolean hasDominatorTree = result.getDominatorTreeEntries() != null
                && !result.getDominatorTreeEntries().isEmpty();
        model.addAttribute("hasDominatorTree", hasDominatorTree);

        model.addAttribute("llmChatRestoreIncludeHistory", llmConfig.isLlmChatRestoreIncludeHistory());

        return "analyze";
    }

    // ── A4 1페이지 PDF 리포트 미리보기 + HTML fallback ────────────

    @GetMapping("/analyze/{filename:.+}/print-preview")
    public String printPreviewPage(@PathVariable String filename, Model model) {
        String safe = FilenameValidator.validate(filename);
        HeapAnalysisResult result = analyzerService.getCachedResult(safe);
        if (result == null
                || result.getAnalysisStatus() != HeapAnalysisResult.AnalysisStatus.SUCCESS) {
            return "redirect:/analyze/result/" + HttpHeaderValues.pathSegment(safe);
        }
        model.addAttribute("filename", safe);
        String base = safe.replaceAll("\\.(hprof|bin|dump)(\\.gz)?$", "");
        model.addAttribute("baseName", base);
        model.addAttribute("downloadName", base + "-report.pdf");
        return "analyze-print-preview";
    }

    @GetMapping("/analyze/{filename:.+}/print-html")
    public String printHtmlPage(@PathVariable String filename, Model model) {
        String safe = FilenameValidator.validate(filename);
        HeapAnalysisResult result = analyzerService.getCachedResult(safe);
        if (result == null
                || result.getAnalysisStatus() != HeapAnalysisResult.AnalysisStatus.SUCCESS) {
            return "redirect:/analyze/result/" + HttpHeaderValues.pathSegment(safe);
        }
        pdfReportService.buildPrintModel(safe, result).forEach(model::addAttribute);
        return "analyze-print";
    }

    // ── 파일 삭제 (form POST → redirect) ────────────────────────

    @PostMapping("/delete/{filename:.+}")
    public String deleteFile(@PathVariable String filename,
                             @RequestHeader(value = "Referer", required = false) String referer,
                             RedirectAttributes redirectAttributes,
                             Authentication authentication) {
        filename = FilenameValidator.validate(filename);
        String who = AuthUtil.who(authentication);
        logger.info("[Delete] Request received: filename={}, by={}", filename, who);
        try {
            analyzerService.deleteFile(filename);
            logger.info("[Delete] Success: {} (by={})", filename, who);
            redirectAttributes.addFlashAttribute("success", "Deleted: " + filename);
        } catch (Exception e) {
            logger.error("[Delete] Failed for '{}' by={}: {}", filename, who, e.getMessage());
            redirectAttributes.addFlashAttribute("error", PublicErrors.text(logger, "Delete failed", e));
        }
        if (referer != null && referer.contains("/files")) {
            return "redirect:/files";
        }
        return "redirect:/";
    }

    // ── 두 덤프 비교 ────────────────────────────────────────────

    @GetMapping("/compare")
    public String compareDumps(
            @RequestParam(required = false) String base,
            @RequestParam(required = false) String target,
            Model model,
            Authentication authentication) {
        if (base == null || target == null || base.isEmpty() || target.isEmpty()) {
            return "compare";
        }
        base = FilenameValidator.validate(base);
        target = FilenameValidator.validate(target);

        HeapAnalysisResult baseResult   = analyzerService.getCachedResult(base);
        HeapAnalysisResult targetResult = analyzerService.getCachedResult(target);

        if (baseResult == null || targetResult == null) {
            model.addAttribute("error",
                "Both files must be analyzed before comparison. " +
                "Please analyze: " +
                (baseResult == null ? base : "") + " " +
                (targetResult == null ? target : ""));
            return "compare";
        }

        model.addAttribute("baseResult",   baseResult);
        model.addAttribute("targetResult", targetResult);
        model.addAttribute("baseFile",   base);
        model.addAttribute("targetFile", target);

        // ── Compare 빌더 4종 호출 ────────────────────────────────────────
        List<ClassDiff>     classDiffs;
        List<HistogramDiff> histogramDiffs;
        List<SuspectDiff>   suspectDiffs;
        KpiDiff             kpi;
        try {
            classDiffs     = aggregator.buildClassDiffs(baseResult, targetResult, 50);
            histogramDiffs = aggregator.buildHistogramDiffs(baseResult, targetResult, 30);
            suspectDiffs   = aggregator.buildSuspectDiffs(baseResult, targetResult);
            kpi            = aggregator.buildKpiDiff(baseResult, targetResult);
        } catch (Exception ex) {
            logger.error("[Compare] 비교 데이터 구성 실패 base={} target={}: {}", base, target, ex.getMessage(), ex);
            model.addAttribute("error", PublicErrors.text(logger, "비교 데이터 구성 중 오류가 발생했습니다", ex));
            return "compare";
        }

        model.addAttribute("kpi", kpi);
        model.addAttribute("classDiffs", classDiffs);
        model.addAttribute("histogramDiffs", histogramDiffs);
        model.addAttribute("suspectDiffs", suspectDiffs);

        // 비교 이력 자동 저장 (60초 dedupe). 저장 실패해도 화면은 정상 렌더.
        try {
            int baseSuspectCnt   = baseResult.getLeakSuspects()   != null ? baseResult.getLeakSuspects().size()   : 0;
            int targetSuspectCnt = targetResult.getLeakSuspects() != null ? targetResult.getLeakSuspects().size() : 0;
            String user = authentication != null ? authentication.getName() : "unknown";
            comparisonHistoryService.recordComparison(base, target, kpi, baseSuspectCnt, targetSuspectCnt, user);
        } catch (Exception ex) {
            logger.warn("[CompareHistory] Failed to record comparison: {}", ex.getMessage());
        }

        // 보조 count (배너 표시용)
        model.addAttribute("baseSuspectCount",   baseResult.getLeakSuspects()   != null ? baseResult.getLeakSuspects().size()   : 0);
        model.addAttribute("targetSuspectCount", targetResult.getLeakSuspects() != null ? targetResult.getLeakSuspects().size() : 0);
        model.addAttribute("baseThreadCount",    baseResult.getThreadInfos()    != null ? baseResult.getThreadInfos().size()    : 0);
        model.addAttribute("targetThreadCount",  targetResult.getThreadInfos()  != null ? targetResult.getThreadInfos().size()  : 0);

        // 헤더 카드 컴팩트 메타 — 덤프 파일 mtime 을 yyyy-MM-dd HH:mm 으로 포맷
        SimpleDateFormat dateFmt = new SimpleDateFormat("yyyy-MM-dd HH:mm");
        model.addAttribute("baseModifiedFmt",   baseResult.getLastModified()   > 0 ? dateFmt.format(new java.util.Date(baseResult.getLastModified()))   : "—");
        model.addAttribute("targetModifiedFmt", targetResult.getLastModified() > 0 ? dateFmt.format(new java.util.Date(targetResult.getLastModified())) : "—");

        // 기존 호환: 단순 heap delta (Top 영역 헤더에서 사용 가능)
        long heapDelta = kpi.getUsedHeapDelta();
        model.addAttribute("heapDelta", FormatUtils.formatBytes(Math.abs(heapDelta)));
        model.addAttribute("heapDeltaSign", heapDelta >= 0 ? "+" : "-");
        model.addAttribute("heapDeltaUp", heapDelta > 0);

        return "compare";
    }
}
