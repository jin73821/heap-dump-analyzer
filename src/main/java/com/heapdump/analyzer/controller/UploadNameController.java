package com.heapdump.analyzer.controller;

import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.service.CoreDumpAnalyzerService;
import com.heapdump.analyzer.service.HeapDumpAnalyzerService;
import com.heapdump.analyzer.util.AuthUtil;
import com.heapdump.analyzer.util.FileTypeRules;
import com.heapdump.analyzer.util.FilenameValidator;
import com.heapdump.analyzer.util.UniqueNames;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.io.File;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 업로드 전 이름 확인 (2026-12-23, v2.8.1) — 전송을 시작하기 전에 같은 이름이 있는지 보고, 있으면 시각을 붙인 이름을 제안한다.
 * 모든 업로드 화면이 {@code /js/upload-name.js} 로 이 API 하나를 쓴다.
 *
 * <p>안내용이다. 아무것도 예약하지 않으며, 덮어쓰기는 각 업로드 API 가 저장할 때 다시 막는다(409 {@code DUPLICATE_NAME}).
 */
@RestController
public class UploadNameController {

    private static final Logger logger = LoggerFactory.getLogger(UploadNameController.class);
    /** 한 번에 물을 수 있는 이름 수 — 업로드 화면의 한 묶음보다 넉넉하게. */
    static final int MAX_ITEMS = 200;

    private final HeapDumpConfig config;
    private final CoreDumpAnalyzerService coreService;
    private final HeapDumpAnalyzerService heapService;

    public UploadNameController(HeapDumpConfig config, CoreDumpAnalyzerService coreService, HeapDumpAnalyzerService heapService) {
        this.heapService = heapService;
        this.config = config;
        this.coreService = coreService;
    }

    /**
     * @param type heapdump(기본) · coredump · exec · gclog · threaddump · sosreport
     * @param size 실행 파일만 쓴다 — 크기가 같으면 같은 파일일 수 있어 충돌로 보지 않는다
     * @param core 실행 파일을 연결할 서버의 코어. 새 코어와 함께 올리면 없음
     */
    public record Item(String type, String filename, Long size, String core) {}
    public record Request(List<Item> items) {}

    @PostMapping("/api/upload/check-names")
    public ResponseEntity<Map<String, Object>> checkNames(@RequestBody Request request, Authentication principal) {
        List<Item> items = request == null || request.items() == null ? List.of() : request.items();
        if (items.size() > MAX_ITEMS) {
            return ResponseEntity.badRequest().body(Map.of("error", "한 번에 " + MAX_ITEMS + "개까지 확인할 수 있습니다."));
        }
        LocalDateTime now = LocalDateTime.now();      // 한 묶음은 같은 시각 — 회전 로그 세트가 한 계열로 남는다
        Set<String> claimed = new HashSet<>();        // 같은 묶음 안의 다른 파일이 쓸 이름(저장 디렉토리 + 이름)
        List<Map<String, Object>> results = new ArrayList<>();
        for (Item it : items) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("filename", it == null ? null : it.filename());
            r.put("exists", false);
            results.add(r);
            String name = safeName(it);
            if (name == null) continue;               // 잘못된 이름은 업로드 API 가 사유와 함께 거부한다
            File dir = dirOf(it.type());
            Predicate<String> stored = isHeap(it.type()) ? UniqueNames.inHeapDir(dir) : UniqueNames.inDir(dir);
            Predicate<String> inBatch = n -> claimed.contains(claimKey(it.type(), dir, n));
            boolean exists = inBatch.test(name) || ("exec".equals(it.type())
                    ? coreService.execNameConflicts(it.core(), name, it.size() == null ? -1 : it.size())
                    : stored.test(name));
            String use = name;
            // 파일은 지웠는데 분석 결과가 남은 이름 — 그대로 올리면 옛 결과가 새 파일의 것처럼 보인다. 결과를 지울지 이름을 바꿀지 고르게 한다
            Predicate<String> preserved = n -> isHeap(it.type()) && heapService.hasPreservedAnalysis(n);
            boolean onlyAnalysis = !exists && preserved.test(name);
            if (onlyAnalysis) {
                claimed.add(claimKey(it.type(), dir, name));     // 지우고 올리면 이 이름을 쓴다
                String record = FileTypeRules.listingName(name);
                boolean running = heapService.isInProgress(record);
                r.put("preserved", true);
                r.put("canDelete", !running && AuthUtil.isAdmin(principal));
                r.put("analyzing", running);
                heapService.findHistoryEntity(record).map(h -> h.getAnalyzedAt())
                        .ifPresent(t -> r.put("analyzedAt", t.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))));
            }
            if (exists || onlyAnalysis) {
                use = UniqueNames.timestamped(name, now, stored.or(inBatch).or(preserved));
                r.put("exists", exists);
                r.put("suggestedName", use);
                logger.info("[Upload Check] action={} type={} file={} suggested={} by={}", onlyAnalysis ? "preserved-analysis" : "duplicate-name",
                        AuthUtil.logSafe(it.type()), AuthUtil.logSafe(name), AuthUtil.logSafe(use), AuthUtil.who(principal));
            }
            claimed.add(claimKey(it.type(), dir, use));
        }
        return ResponseEntity.ok(Map.of("results", results));
    }

    private static String safeName(Item it) {
        if (it == null || it.filename() == null) return null;
        try {
            return FilenameValidator.validateSafe(new File(it.filename()).getName());
        } catch (IllegalArgumentException e) {
            logger.debug("[Upload Check] 이름 검증 실패 — 업로드 API 에 맡긴다: {}", e.getMessage());
            return null;
        }
    }

    /** 힙은 X 와 X.gz 가 같은 덤프라 목록 이름으로 견준다. */
    private static String claimKey(String type, File dir, String name) {
        return dir + File.separator + (isHeap(type) ? FileTypeRules.listingName(name) : name);
    }

    private static boolean isHeap(String type) {
        return !("coredump".equals(type) || "exec".equals(type) || "gclog".equals(type)
                || "threaddump".equals(type) || "sosreport".equals(type));
    }

    private File dirOf(String type) {
        if (isHeap(type)) return new File(config.getDumpFilesDirectory());
        return switch (type) {
            case "gclog" -> new File(config.getGcLogDumpFilesDirectory());
            case "threaddump" -> new File(config.getThreadDumpDumpFilesDirectory());
            case "sosreport" -> new File(config.getSosReportDumpFilesDirectory());
            default -> coreService.dumpFilesDir();
        };
    }
}
