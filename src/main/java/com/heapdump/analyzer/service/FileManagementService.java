package com.heapdump.analyzer.service;

import java.nio.file.FileAlreadyExistsException;
import java.util.UUID;
import java.util.function.Predicate;
import java.time.LocalDateTime;
import com.heapdump.analyzer.util.DuplicateNameException;
import com.heapdump.analyzer.util.StoreFiles;
import com.heapdump.analyzer.util.UniqueNames;
import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.model.HeapAnalysisResult;
import com.heapdump.analyzer.model.HeapDumpFile;
import com.heapdump.analyzer.util.AuthUtil;
import com.heapdump.analyzer.util.FilenameValidator;
import com.heapdump.analyzer.util.FormatUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * 파일 관리 서비스 (Phase 4A-4).
 *
 * 책임:
 *   - 디렉토리 helper: dumpFilesDirectory / tmpDirectory / resultDirectory / resultJsonFile
 *   - 파일명 유틸: isValidHeapDumpFile / stripExtension / getExtension
 *   - 중복 검사: computePartialHash / checkDuplicate (바꿀 이름은 util/UniqueNames)
 *   - 조회: listFiles / getFile
 *   - I/O: uploadFile / deleteFile / compressDumpFile / decompressDumpFile / cleanupDuplicateGzFiles
 *
 * 분석 파이프라인 결합도 높은 메서드는 HeapDumpAnalyzerService 잔존:
 *   - cleanupTmpDir / moveZipsToResultDir / moveArtifactsToResultDir / deleteHistory(DB) / 마이그레이션
 */
@Component
public class FileManagementService {

    private static final Logger logger = LoggerFactory.getLogger(FileManagementService.class);

    private static final String RESULT_JSON         = "result.json";
    private static final String TMP_DIR_NAME        = "tmp";
    private static final String FILE_CLASSIFICATIONS = "file-classifications.properties";
    private static final String CORE_EXEC_PAIRS      = "core-exec-pairs.properties";

    private final HeapDumpConfig config;
    private final HeapAnalysisResultCache resultCache;

    public FileManagementService(HeapDumpConfig config, HeapAnalysisResultCache resultCache) {
        this.config = config;
        this.resultCache = resultCache;
    }

    // ── 디렉토리 helper ──────────────────────────────────────────

    public File dumpFilesDirectory() {
        return new File(config.getDumpFilesDirectory());
    }

    public File tmpDirectory() {
        return new File(config.getHeapDumpDirectory(), TMP_DIR_NAME);
    }

    /**
     * 결과 디렉토리 — 확장자를 **포함한 파일명** 그대로 사용한다.
     *
     * 과거에는 stripExtension(base) 을 썼는데, 분석 후 원본이 gzip 되면 `X.hprof` 와 `X.hprof.gz` 가
     * analysis_history 상 별개 행이면서 결과 디렉토리는 base 하나를 공유했다. 뒤에 실행된 분석이
     * 앞 결과(ZIP/.index/result.json)를 덮어써 두 행 중 하나는 결과를 잃었다.
     * 파일명 단위로 분리해 히스토리 행 ↔ 결과 디렉토리를 1:1 로 만든다.
     * (디렉토리 **내부** 산출물 이름은 MAT 가 hprof base 로 생성하므로 여전히 base 기준.)
     */
    public File resultDirectory(String filename) {
        return new File(config.getDataDirectory(), new File(filename).getName());
    }

    /** 구 스킴(확장자 제거 base) 결과 디렉토리 — 기동 시 1회 마이그레이션 전용. */
    public File legacyResultDirectory(String filename) {
        return new File(config.getDataDirectory(), stripExtension(filename));
    }

    public File resultJsonFile(String filename) {
        return new File(resultDirectory(filename), RESULT_JSON);
    }

    // ── 파일명 유틸 ───────────────────────────────────────────────

    public boolean isValidHeapDumpFile(String name) {
        if (name == null) return false;
        String l = name.toLowerCase();
        return l.endsWith(".hprof") || l.endsWith(".bin") || l.endsWith(".dump") || l.endsWith(".dmp")
                || l.endsWith(".gz");
    }

    /**
     * listFiles / checkDuplicate 용 통합 필터.
     * allowAllExtensions=true 면 확장자 무관 — 단, 디렉토리·숨김 파일은 항상 제외.
     */
    boolean isListableDumpFile(File dir, String name, boolean allowAllExtensions) {
        if (name == null || name.isEmpty() || name.charAt(0) == '.') return false;
        if (!allowAllExtensions) return isValidHeapDumpFile(name);
        File f = new File(dir, name);
        return f.isFile();
    }

    /** `.hprof.gz` → base name (strip `.gz` first, then `.hprof`). */
    public String stripExtension(String name) {
        String l = name.toLowerCase();
        if (l.endsWith(".gz")) {
            name = name.substring(0, name.length() - 3);
        }
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    /** MAT 가 덤프 옆에 만드는 인덱스 종류 — {@code {base}.{종류}.index} (MAT 1.16 실측). */
    static final java.util.Set<String> MAT_INDEX_KINDS = java.util.Set.of(
            "a2s", "domIn", "domOut", "i2sv2", "idx", "inbound", "o2c", "o2hprof", "o2ret", "outbound");

    /**
     * {@code name} 이 덤프 {@code base} 의 MAT 산출물인가 — {@code {base}.index}·{@code {base}.threads}·
     * {@code {base}.{종류}.index}({@link #MAT_INDEX_KINDS})만 참이다 (보안 조사 S3-008).
     * 이름 앞부분만 같은 다른 덤프({@code app.prod.hprof}·{@code app.20261215.hprof.gz})나 실행 파일은 거짓이다.
     */
    public static boolean isMatArtifactOf(String base, String name) {
        if (base == null || base.isEmpty() || name == null || !name.startsWith(base + ".")) return false;
        String rest = name.substring(base.length() + 1);
        if (rest.equals("index") || rest.equals("threads")) return true;
        if (!rest.endsWith(".index")) return false;
        return MAT_INDEX_KINDS.contains(rest.substring(0, rest.length() - ".index".length()));
    }

    public String getExtension(String name) {
        int dot = name.lastIndexOf('.');
        return (dot > 0 && dot < name.length() - 1) ? name.substring(dot + 1) : "";
    }

    // ── 중복 검사 ─────────────────────────────────────────────────

    public String computePartialHash(File file, int bytes) throws IOException, NoSuchAlgorithmException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        String fname = file.getName();
        boolean heapGz = isValidHeapDumpFile(fname) && fname.toLowerCase().endsWith(".gz");
        try (InputStream is = heapGz
                ? new GZIPInputStream(new FileInputStream(file))
                : new FileInputStream(file)) {
            byte[] buf = new byte[8192];
            int totalRead = 0;
            while (totalRead < bytes) {
                int read = is.read(buf, 0, Math.min(buf.length, bytes - totalRead));
                if (read < 0) break;
                digest.update(buf, 0, read);
                totalRead += read;
            }
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : digest.digest()) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    public Map<String, String> checkDuplicate(String filename, long fileSize, String partialHash) {
        return checkDuplicate(filename, fileSize, partialHash, false);
    }

    public Map<String, String> checkDuplicate(String filename, long fileSize, String partialHash,
                                              boolean allowAllExtensions) {
        Map<String, String> result = new LinkedHashMap<>();
        File dir = dumpFilesDirectory();
        File[] files = dir.listFiles((d, n) -> isListableDumpFile(d, n, allowAllExtensions));
        if (files == null) {
            result.put("status", "OK");
            return result;
        }

        boolean nameMatch = false;
        for (File f : files) {
            String fName = f.getName();
            long existingSize;
            boolean isGz = isValidHeapDumpFile(fName) && fName.toLowerCase().endsWith(".gz");
            if (isGz) {
                String displayName = fName.substring(0, fName.length() - 3);
                HeapAnalysisResult cached = resultCache.get(displayName);
                existingSize = (cached != null && cached.getOriginalFileSize() > 0)
                        ? cached.getOriginalFileSize() : -1;
            } else {
                existingSize = f.length();
            }

            String existingDisplayName = isGz ? fName.substring(0, fName.length() - 3) : fName;
            // X 와 X.gz 는 같은 덤프다 — 올리는 쪽이 .gz 여도 목록 이름으로 견준다
            if (existingDisplayName.equals(com.heapdump.analyzer.util.FileTypeRules.listingName(filename)) || fName.equals(filename)) {
                nameMatch = true;
            }

            if (existingSize == fileSize) {
                try {
                    String existingHash = computePartialHash(f, 65536);
                    if (existingHash.equals(partialHash)) {
                        result.put("status", "DUPLICATE_CONTENT");
                        result.put("existingFilename", existingDisplayName);
                        logger.debug("[Upload Check] Duplicate content: '{}' matches '{}'", filename, existingDisplayName);
                        return result;
                    }
                } catch (Exception e) {
                    logger.debug("[Upload Check] Hash computation failed for {}: {}", fName, e.getMessage());
                }
            }
        }

        if (nameMatch) {
            result.put("status", "DUPLICATE_NAME");
            result.put("existingFilename", filename);
            result.put("suggestedName", UniqueNames.timestamped(filename, LocalDateTime.now(), UniqueNames.inHeapDir(dir)));
            // 운영 로그(사용자 포함)는 HeapFileApiController.checkUploadDuplicate 가 남긴다 — 여기는 상세만.
            logger.debug("[Upload Check] Name conflict: '{}' (suggestedName={})", filename, result.get("suggestedName"));
            return result;
        }

        result.put("status", "OK");
        return result;
    }

    // ── 조회 ──────────────────────────────────────────────────────

    public List<HeapDumpFile> listFiles() {
        return listFiles(FilenameValidator.isAllowAllExtensions());
    }

    /**
     * dumpfiles/ 디렉토리의 파일 목록을 반환.
     * @param allowAllExtensions true 면 확장자 화이트리스트(.hprof/.bin/.dump/.dmp 및 .gz) 우회 — 디렉토리/숨김파일만 제외.
     */
    public List<HeapDumpFile> listFiles(boolean allowAllExtensions) {
        List<HeapDumpFile> result = new ArrayList<>();

        File dir = dumpFilesDirectory();
        File[] files = dir.listFiles((d, n) -> isListableDumpFile(d, n, allowAllExtensions));
        Set<String> existing = new HashSet<>();
        if (files != null) {
            for (File f : files) {
                // 목록 이름 규칙은 FileTypeRules.listingName 단일 출처 — 업로드 기록도 같은 이름으로 남긴다
                String displayName = com.heapdump.analyzer.util.FileTypeRules.listingName(f.getName());
                boolean compressed = !displayName.equals(f.getName());
                if (!existing.contains(displayName)) {
                    HeapDumpFile hdf = new HeapDumpFile();
                    hdf.setName(displayName);
                    hdf.setPath(f.getAbsolutePath());
                    hdf.setSize(f.length());
                    hdf.setLastModified(f.lastModified());
                    if (compressed) {
                        hdf.setCompressed(true);
                        hdf.setCompressedSize(f.length());
                        HeapAnalysisResult cached = resultCache.get(displayName);
                        if (cached != null && cached.getOriginalFileSize() > 0) {
                            hdf.setOriginalSize(cached.getOriginalFileSize());
                            hdf.setSize(cached.getOriginalFileSize());
                        } else {
                            hdf.setOriginalSize(f.length());
                        }
                    }
                    result.add(hdf);
                    existing.add(displayName);
                }
            }
        }

        result.sort(Comparator.comparingLong(HeapDumpFile::getLastModified).reversed());
        return result;
    }

    // ── I/O ───────────────────────────────────────────────────────

    /**
     * MultipartFile 을 dumpfiles/ 디렉토리에 저장. 검증 + 중복 차단 포함.
     * @param allowAllExtensions true 면 확장자 화이트리스트 검증 우회 (운영자가 토글로 설정)
     * @return 저장된 파일명 (path 제거된)
     */
    public String uploadFile(MultipartFile file, boolean allowAllExtensions) throws IOException {
        return uploadFile(file, allowAllExtensions, n -> false, null);
    }

    /**
     * @param preserved     파일은 없는데 분석 결과가 남은 이름인가 — 그대로 저장하면 옛 결과가 새 파일의 것처럼 보인다
     * @param purgeAnalysis 그 결과를 지우는 동작(사용자가 고른 경우만). null 이면 저장하지 않고 {@link DuplicateNameException}
     */
    public String uploadFile(MultipartFile file, boolean allowAllExtensions,
                             Predicate<String> preserved, java.util.function.Consumer<String> purgeAnalysis) throws IOException {
        if (file.isEmpty()) {
            logger.warn("[Upload] Rejected: empty file");
            throw new IllegalArgumentException("File is empty");
        }

        String originalName = file.getOriginalFilename();
        String filename = Optional.ofNullable(originalName)
                .map(n -> new File(n).getName()).filter(n -> !n.isEmpty())
                .orElseThrow(() -> {
                    logger.warn("[Upload] Rejected: invalid or missing filename");
                    return new IllegalArgumentException("Invalid filename");
                });
        // 보안 조사 S3-010: 줄바꿈·탭·ESC 가 든 이름은 받지 않는다 — 감사 로그·DB 에 그대로 들어가 가짜 로그 줄을 만든다
        if (FilenameValidator.hasControlChars(filename)) {
            logger.warn("[Upload] Rejected: control characters in filename '{}'", AuthUtil.logSafe(filename));
            throw new IllegalArgumentException("Invalid filename: contains control characters");
        }

        logger.info("[Upload] Started: filename={}, size={}, contentType={}, allowAllExtensions={}",
                filename, FormatUtils.formatBytes(file.getSize()), file.getContentType(), allowAllExtensions);

        if (!allowAllExtensions && !isValidHeapDumpFile(filename)) {
            String ext = getExtension(filename);
            logger.warn("[Upload] Rejected: invalid extension '{}' for file '{}'. Allowed: .hprof, .bin, .dump, .dmp (+ .gz)",
                    ext, filename);
            throw new IllegalArgumentException(
                    "'" + ext + "' is not a supported file type. Only .hprof, .bin, .dump, .dmp (+ .gz) files are allowed.");
        }

        File dumpDir = dumpFilesDirectory();
        Files.createDirectories(dumpDir.toPath());

        Predicate<String> taken = UniqueNames.inHeapDir(dumpDir);
        Predicate<String> unusable = taken.or(preserved);   // 제안하는 이름은 둘 다 피한다
        if (taken.test(filename)) throw duplicateName(filename, unusable);
        if (purgeAnalysis == null && preserved.test(filename)) throw preservedAnalysis(filename, unusable);

        // tmp/ 에 다 받은 뒤에만 옮긴다 — 받는 도중의 파일이 목록에 보이거나, 디스크 부족으로 끊긴 반쪽 파일이 남아
        // 같은 이름의 재업로드를 막지 않게 한다. 남은 .part 는 기동 시 cleanupTmpDir 가 지운다
        Path target = dumpDir.toPath().resolve(filename);
        Files.createDirectories(tmpDirectory().toPath());
        Path part = tmpDirectory().toPath().resolve("upload-" + UUID.randomUUID() + ".part");
        try (InputStream in = file.getInputStream()) {
            Files.copy(in, part);
            synchronized (uploadPlaceLock) {   // X 와 X.gz 를 동시에 올리면 이름이 달라 이동만으로는 막히지 않는다
                if (taken.test(filename)) throw duplicateName(filename, unusable);
                if (preserved.test(filename)) {
                    if (purgeAnalysis == null) throw preservedAnalysis(filename, unusable);
                    purge(filename, preserved, purgeAnalysis);   // 다 받은 뒤, 넣기 직전에만 지운다
                }
                StoreFiles.moveNoReplace(part, target);
            }
        } catch (FileAlreadyExistsException e) {
            throw duplicateName(filename, unusable);
        } catch (IOException e) {
            logger.error("[Upload] Failed to write file '{}' to dumpfiles: {}", filename, e.getMessage(), e);
            throw e;
        } finally {
            Files.deleteIfExists(part);
        }

        long writtenSize = Files.size(target);
        logger.info("[Upload] Completed: filename={}, writtenSize={}, path={} (dumpfiles)",
                filename, FormatUtils.formatBytes(writtenSize), target.toAbsolutePath());
        return filename;
    }

    private final Object uploadPlaceLock = new Object();

    /** 남은 분석 결과를 지운다. 지워지지 않았으면 파일을 넣지 않는다 — 넣으면 옛 결과가 새 파일에 붙는다. */
    private static void purge(String filename, Predicate<String> preserved, java.util.function.Consumer<String> purgeAnalysis) throws IOException {
        String failed = "기존 분석 결과를 지우지 못해 업로드하지 않았습니다: " + filename;
        try {
            purgeAnalysis.accept(filename);
        } catch (RuntimeException e) {
            throw new IOException(failed, e);
        }
        if (preserved.test(filename)) throw new IOException(failed);
    }

    private DuplicateNameException preservedAnalysis(String filename, Predicate<String> unusable) {
        logger.warn("[Upload] Rejected: preserved analysis exists for '{}' (dump file deleted) — not stored", filename);
        return new DuplicateNameException("지운 파일의 분석 결과가 같은 이름으로 남아 있습니다: '" + filename
                + "'. 이름을 바꾸거나 기존 분석 결과를 지운 뒤 업로드해 주세요.",
                UniqueNames.timestamped(filename, LocalDateTime.now(), unusable), true);
    }

    private DuplicateNameException duplicateName(String filename, Predicate<String> taken) {
        logger.warn("[Upload] Rejected: same filename already exists '{}' (dumpfiles, .gz pair included) — not overwritten", filename);
        return new DuplicateNameException("동일한 이름의 파일이 이미 존재합니다: '" + filename + "'. 다른 이름으로 변경 후 업로드해 주세요.",
                UniqueNames.timestamped(filename, LocalDateTime.now(), taken));
    }

    /**
     * 파일 다운로드용 경로 조회. dumpfiles → legacy root → tmp 순으로 탐색.
     * .gz 압축본도 확인.
     */
    public File getFile(String filename) throws IOException {
        filename = new File(filename).getName();
        File file = new File(config.getDumpFilesDirectory(), filename);
        if (!file.exists()) {
            File gzFile = new File(config.getDumpFilesDirectory(), filename + ".gz");
            if (gzFile.exists()) return gzFile;
            file = new File(config.getHeapDumpDirectory(), filename);
        }
        if (!file.exists()) {
            File gzFile = new File(config.getHeapDumpDirectory(), filename + ".gz");
            if (gzFile.exists()) return gzFile;
        }
        if (!file.exists()) {
            File tmpFile = new File(tmpDirectory(), filename);
            if (tmpFile.exists()) return tmpFile;
        }
        if (file.exists() && file.isFile()) return file;
        throw new FileNotFoundException("File not found: " + filename);
    }

    /**
     * 힙덤프 파일만 삭제 (분석 결과 보존). .gz 및 관련 인덱스 파일도 함께.
     */
    public void deleteFile(String filename) throws IOException {
        String safe = new File(filename).getName();
        File file = new File(config.getDumpFilesDirectory(), safe);
        File tmpFile = new File(tmpDirectory(), safe);

        logger.info("[Delete] Started: filename={}", safe);

        if (tmpFile.exists()) {
            long tmpSize = tmpFile.length();
            if (tmpFile.delete()) {
                logger.info("[Delete] Tmp file deleted: filename={}, size={}", safe, FormatUtils.formatBytes(tmpSize));
            } else {
                logger.warn("[Delete] Failed to delete tmp file: {}", safe);
            }
        }

        File gzFile = new File(config.getDumpFilesDirectory(), safe + ".gz");

        if (!file.exists() && !tmpFile.exists() && !gzFile.exists()) {
            logger.warn("[Delete] Heap dump file not found: {}", safe);
            throw new FileNotFoundException("File not found: " + safe);
        }

        if (file.exists()) {
            long fileSize = file.length();
            if (!file.delete()) {
                logger.error("[Delete] Failed to delete heap dump file: {}", safe);
                throw new IOException("Failed to delete: " + safe);
            }
            logger.info("[Delete] Heap dump file deleted: filename={}, size={}", safe, FormatUtils.formatBytes(fileSize));
        }

        if (gzFile.exists()) {
            long gzSize = gzFile.length();
            if (gzFile.delete()) {
                logger.info("[Delete] Compressed file deleted: filename={}, size={}", gzFile.getName(), FormatUtils.formatBytes(gzSize));
            } else {
                logger.warn("[Delete] Failed to delete compressed file: {}", gzFile.getName());
            }
        }

        // 관련 MAT 인덱스 파일 삭제 (예: heapdump.a2s.index, heapdump.threads 등)
        // 보안 조사 S3-008: 종전엔 '{base}.' 로 시작하는 파일을 전부 지워 app.hprof 삭제가 app.prod.hprof·app.20261215.hprof.gz 까지 지웠다.
        String baseName = stripExtension(safe);
        File parentDir = dumpFilesDirectory();
        File[] relatedFiles = parentDir.listFiles((dir, name) -> isMatArtifactOf(baseName, name));
        int relatedCount = 0;
        if (relatedFiles != null) {
            for (File related : relatedFiles) {
                if (related.isFile()) {
                    if (related.delete()) {
                        relatedCount++;
                        logger.debug("[Delete] Related file deleted: {}", related.getName());
                    } else {
                        logger.warn("[Delete] Failed to delete related file: {}", related.getName());
                    }
                }
            }
        }
        if (relatedCount > 0) {
            logger.info("[Delete] {} related index files deleted for '{}'", relatedCount, safe);
        }

        logger.info("[Delete] Completed: heap dump file deleted for '{}', analysis data preserved in data/", safe);
    }

    // ── 파일 분류 저장/로드 ──────────────────────────────────────────

    private File fileClassificationsFile() {
        return new File(config.getDataDirectory(), FILE_CLASSIFICATIONS);
    }

    public Map<String, String> loadFileClassifications() {
        File f = fileClassificationsFile();
        Properties p = new Properties();
        if (f.exists()) {
            try (InputStream is = new FileInputStream(f)) {
                p.load(is);
            } catch (IOException e) {
                logger.warn("[FileMeta] Load failed: {}", e.getMessage());
            }
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (String key : p.stringPropertyNames()) {
            result.put(key, p.getProperty(key));
        }
        return result;
    }

    public synchronized void saveFileClassification(String filename, String fileType) throws IOException {
        File dir = new File(config.getDataDirectory());
        Files.createDirectories(dir.toPath());
        File f = fileClassificationsFile();
        Properties p = new Properties();
        if (f.exists()) {
            try (InputStream is = new FileInputStream(f)) {
                p.load(is);
            } catch (IOException e) {
                logger.warn("[FileMeta] Load failed during save: {}", e.getMessage());
            }
        }
        p.setProperty(filename, fileType);
        try (OutputStream os = new FileOutputStream(f)) {
            p.store(os, null);
        }
        logger.info("[FileMeta] Saved classification: {}={}", filename, fileType);
    }

    /** 분류 라벨 제거 — 파일이 다른 저장소로 옮겨 가 라벨이 남으면 같은 이름의 새 파일에 잘못 붙는다(2026-09-14). */
    public synchronized void removeFileClassification(String filename) throws IOException {
        File f = fileClassificationsFile();
        if (!f.exists()) return;
        Properties p = new Properties();
        try (InputStream is = new FileInputStream(f)) {
            p.load(is);
        }
        if (p.remove(filename) == null) return;
        try (OutputStream os = new FileOutputStream(f)) {
            p.store(os, null);
        }
        logger.info("[FileMeta] Removed classification: {}", filename);
    }

    // ── 코어-실행파일 페어링 저장/로드 ──────────────────────────────────

    private File coreExecPairsFile() {
        return new File(config.getDataDirectory(), CORE_EXEC_PAIRS);
    }

    public Map<String, String> loadCoreExecPairings() {
        File f = coreExecPairsFile();
        Properties p = new Properties();
        if (f.exists()) {
            try (InputStream is = new FileInputStream(f)) {
                p.load(is);
            } catch (IOException e) {
                logger.warn("[CoreExecPair] Load failed: {}", e.getMessage());
            }
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (String key : p.stringPropertyNames()) {
            result.put(key, p.getProperty(key));
        }
        return result;
    }

    public synchronized void saveCoreExecPairing(String coreFilename, String execFilename) throws IOException {
        File dir = new File(config.getDataDirectory());
        Files.createDirectories(dir.toPath());
        File f = coreExecPairsFile();
        Properties p = new Properties();
        if (f.exists()) {
            try (InputStream is = new FileInputStream(f)) {
                p.load(is);
            } catch (IOException e) {
                logger.warn("[CoreExecPair] Load failed during save: {}", e.getMessage());
            }
        }
        p.setProperty(coreFilename, execFilename);
        try (OutputStream os = new FileOutputStream(f)) {
            p.store(os, "core-filename=exec-filename");
        }
        logger.info("[CoreExecPair] Saved pairing: {}={}", coreFilename, execFilename);
    }

    public synchronized void removeCoreExecPairing(String coreFilename) throws IOException {
        File f = coreExecPairsFile();
        if (!f.exists()) return;
        Properties p = new Properties();
        try (InputStream is = new FileInputStream(f)) {
            p.load(is);
        }
        p.remove(coreFilename);
        try (OutputStream os = new FileOutputStream(f)) {
            p.store(os, "core-filename=exec-filename");
        }
        logger.info("[CoreExecPair] Removed pairing for core: {}", coreFilename);
    }

    /**
     * 원본 덤프 파일과 .gz 파일이 동시에 존재하면 .gz 파일을 삭제한다.
     */
    public void cleanupDuplicateGzFiles(File[] files) {
        Set<String> originals = new HashSet<>();
        List<File> gzFiles = new ArrayList<>();

        for (File f : files) {
            String name = f.getName();
            if (name.toLowerCase().endsWith(".gz")) {
                gzFiles.add(f);
            } else {
                originals.add(name);
            }
        }

        for (File gz : gzFiles) {
            String originalName = gz.getName().substring(0, gz.getName().length() - 3);
            if (originals.contains(originalName)) {
                long gzSize = gz.length();
                if (gz.delete()) {
                    logger.info("[Cleanup] 중복 .gz 파일 삭제: {} ({})", gz.getName(), FormatUtils.formatBytes(gzSize));
                } else {
                    logger.warn("[Cleanup] 중복 .gz 파일 삭제 실패: {}", gz.getName());
                }
            }
        }
    }

    /**
     * 분석 완료된 덤프 파일을 gzip 으로 압축한다.
     * 압축 전 디스크 여유 공간이 원본 파일 크기 이상인지 점검.
     */
    public void compressDumpFile(File dumpFile) {
        if (dumpFile == null || !dumpFile.exists() || !dumpFile.isFile()) {
            return;
        }

        if (dumpFile.getName().toLowerCase().endsWith(".gz")) {
            return;
        }

        long fileSize = dumpFile.length();
        long usableSpace = dumpFile.getParentFile().getUsableSpace();

        if (usableSpace < fileSize) {
            logger.warn("[Compress] 디스크 여유 공간 부족으로 압축 건너뜀: 필요={}, 여유={}, 파일={}",
                    FormatUtils.formatBytes(fileSize), FormatUtils.formatBytes(usableSpace), dumpFile.getName());
            return;
        }

        File gzFile = new File(dumpFile.getAbsolutePath() + ".gz");

        if (gzFile.exists()) {
            logger.info("[Compress] 기존 .gz 파일 삭제 후 재압축: {}", gzFile.getName());
            gzFile.delete();
        }

        logger.info("[Compress] 덤프 파일 gzip 압축 시작: {} ({})", dumpFile.getName(), FormatUtils.formatBytes(fileSize));

        try (FileInputStream fis = new FileInputStream(dumpFile);
             FileOutputStream fos = new FileOutputStream(gzFile);
             GZIPOutputStream gzos = new GZIPOutputStream(fos, 8192)) {

            byte[] buffer = new byte[8192];
            int len;
            while ((len = fis.read(buffer)) != -1) {
                gzos.write(buffer, 0, len);
            }
            gzos.finish();
        } catch (IOException e) {
            logger.error("[Compress] gzip 압축 실패: {}", dumpFile.getName(), e);
            if (gzFile.exists()) {
                gzFile.delete();
            }
            return;
        }

        if (!gzFile.exists() || gzFile.length() == 0) {
            logger.error("[Compress] .gz 파일 검증 실패: 파일 없거나 0바이트. 원본 보존: {}", dumpFile.getName());
            if (gzFile.exists()) gzFile.delete();
            return;
        }

        if (dumpFile.delete()) {
            logger.info("[Compress] 압축 완료: {} → {} ({}→{})",
                    dumpFile.getName(), gzFile.getName(),
                    FormatUtils.formatBytes(fileSize), FormatUtils.formatBytes(gzFile.length()));
        } else {
            logger.warn("[Compress] 원본 파일 삭제 실패: {}", dumpFile.getName());
        }
    }

    /**
     * gzip 압축된 덤프 파일을 원본으로 복원. 디스크 여유 공간 점검 (압축 파일 크기의 3배 이상).
     */
    public void decompressDumpFile(File gzFile, File destFile) throws IOException {
        long gzSize = gzFile.length();
        long usableSpace = gzFile.getParentFile().getUsableSpace();

        if (usableSpace < gzSize * 3) {
            throw new IOException("디스크 여유 공간 부족으로 압축 해제 불가: 여유=" +
                    FormatUtils.formatBytes(usableSpace) + ", 압축파일=" + FormatUtils.formatBytes(gzSize));
        }

        logger.info("[Decompress] gzip 압축 해제 시작: {} ({})", gzFile.getName(), FormatUtils.formatBytes(gzSize));

        try (GZIPInputStream gzis = new GZIPInputStream(new FileInputStream(gzFile), 8192);
             FileOutputStream fos = new FileOutputStream(destFile)) {

            byte[] buffer = new byte[8192];
            int len;
            while ((len = gzis.read(buffer)) != -1) {
                fos.write(buffer, 0, len);
            }
        } catch (IOException e) {
            if (destFile.exists()) {
                destFile.delete();
            }
            throw e;
        }

        if (gzFile.delete()) {
            logger.info("[Decompress] 압축 해제 완료: {} → {} ({}→{})",
                    gzFile.getName(), destFile.getName(),
                    FormatUtils.formatBytes(gzSize), FormatUtils.formatBytes(destFile.length()));
        } else {
            logger.warn("[Decompress] 압축 파일 삭제 실패: {}", gzFile.getName());
        }
    }
}
