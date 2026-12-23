package com.heapdump.analyzer.service;

import com.heapdump.analyzer.util.AtomicFiles;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;

/**
 * settings.json 읽기·쓰기 (보안 조치 S6-003, 2026-12-23 — BACKEND_NOTES.md 함정 133).
 *
 * <p>쓰기는 {@link AtomicFiles} 로 통째로 바꾸고, 같은 내용을 {@code settings.json.bak} 에도 남긴다. 파일이 비었거나 깨져 있으면
 * 기본값이 아니라 {@code .bak} 으로 되돌린다 — 기본값은 2차 인증·계정 잠금이 꺼진 상태라 조용히 보안이 풀린다.
 */
final class SettingsFile {

    private static final Logger logger = LoggerFactory.getLogger(SettingsFile.class);

    private SettingsFile() { }

    static Path backupOf(File file) {
        return file.toPath().resolveSibling(file.getName() + ".bak");
    }

    /** 실패하면 던지고 원본은 그대로다. 사본 쓰기 실패는 저장 실패로 보지 않는다. */
    static void write(File file, Map<String, Object> settings, ObjectMapper mapper) throws IOException {
        byte[] json = mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(settings);
        AtomicFiles.write(file.toPath(), json);
        try {
            AtomicFiles.write(backupOf(file), json);
        } catch (IOException e) {
            logger.warn("[Settings] settings.json 사본 저장 실패 — 설정 자체는 저장됨: {}", e.toString());
        }
    }

    /** 사본이 아직 없으면(이 기능을 처음 올린 서버) 지금 파일로 만들어 둔다. */
    static void ensureBackup(File file) {
        Path backup = backupOf(file);
        if (Files.exists(backup)) return;
        try {
            Files.copy(file.toPath(), backup, StandardCopyOption.COPY_ATTRIBUTES);
        } catch (IOException e) {
            logger.warn("[Settings] settings.json 사본을 만들지 못했습니다: {}", e.toString());
        }
    }

    /** 내용이 있는 설정이면 그 맵, 비었거나 깨졌으면 {@code null}. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> read(Path file, ObjectMapper mapper) {
        try {
            byte[] raw = Files.readAllBytes(file);
            if (raw.length == 0) {
                logger.error("[Settings] {} 이(가) 비어 있습니다(0바이트)", file.getFileName());
                return null;
            }
            Map<String, Object> m = mapper.readValue(raw, Map.class);
            if (m == null || m.isEmpty()) {
                logger.error("[Settings] {} 에 설정이 없습니다", file.getFileName());
                return null;
            }
            return m;
        } catch (IOException | JacksonException e) {
            logger.error("[Settings] {} 을(를) 읽지 못했습니다: {}", file.getFileName(), e.getMessage());
            return null;
        }
    }

    /**
     * 읽지 못한 settings.json 을 {@code .corrupted} 로 복사해 두고 {@code .bak} 내용으로 되돌린다.
     * 되돌리기에 실패해도 깨진 원본을 지우지 않는다 — 지우면 다음 기동이 '파일 없음' 으로 보고 기본값을 만든다.
     *
     * @return 되돌린 설정, 쓸 수 있는 사본이 없으면 {@code null}(호출자가 기본값으로 새로 만든다)
     */
    static Map<String, Object> recover(File file, ObjectMapper mapper) {
        Path corrupted = file.toPath().resolveSibling(file.getName() + ".corrupted");
        try {
            Files.copy(file.toPath(), corrupted, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
            logger.info("[Settings] 읽지 못한 파일을 {} 로 남겼습니다", corrupted.getFileName());
        } catch (IOException e) {
            logger.warn("[Settings] 읽지 못한 파일을 따로 남기지 못했습니다: {}", e.toString());
        }
        Path backup = backupOf(file);
        if (!Files.isRegularFile(backup)) return null;
        Map<String, Object> saved = read(backup, mapper);
        if (saved == null) return null;
        try {
            AtomicFiles.write(file.toPath(), Files.readAllBytes(backup));
            logger.warn("[Settings] settings.json 을 마지막 저장본({})으로 되돌렸습니다", backup.getFileName());
        } catch (IOException e) {
            logger.error("[Settings] 마지막 저장본을 읽어 적용하지만 settings.json 에 다시 쓰지 못했습니다: {}", e.toString());
        }
        return saved;
    }
}
