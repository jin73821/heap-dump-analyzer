package com.heapdump.analyzer.util;

import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 채팅 첨부 검사 (보안 조치 S8-005). 크기는 클라이언트가 적은 {@code size} 가 아니라 base64 본문을 풀어 잰다 —
 * 종전엔 {@code size} 를 빼면 얼마든지 보낼 수 있었다.
 */
public final class ChatAttachments {

    public static final int MAX_COUNT = 10;
    public static final long MAX_FILE_BYTES = 5L * 1024 * 1024;
    public static final long MAX_TOTAL_BYTES = 20L * 1024 * 1024;

    private static final Set<String> IMAGE_TYPES = Set.of("image/jpeg", "image/png", "image/gif", "image/webp");
    private static final List<String> TEXT_EXTENSIONS = List.of(
            ".log", ".txt", ".text", ".csv", ".tsv", ".json", ".xml", ".md", ".markdown",
            ".yaml", ".yml", ".properties", ".conf", ".ini", ".out", ".trace", ".gc", ".diff", ".patch");

    private ChatAttachments() {}

    /** 검사 결과 — {@code code} 가 null 이면 통과. {@code files} 는 name·mediaType·data·size 만 담은 새 목록이다. */
    public record Parsed(List<Map<String, Object>> files, boolean hasImage, String code, String error) {
        public boolean ok() { return code == null; }
    }

    public static Parsed parse(Object raw) {
        if (raw == null || raw instanceof List<?> l && l.isEmpty()) return new Parsed(List.of(), false, null, null);
        if (!(raw instanceof List<?> list)) return fail("FILE_INVALID", "첨부 형식이 올바르지 않습니다.");
        if (list.size() > MAX_COUNT) return fail("FILE_TOO_MANY", "파일은 한 번에 " + MAX_COUNT + "개까지 첨부할 수 있습니다.");
        List<Map<String, Object>> out = new ArrayList<>(list.size());
        boolean hasImage = false;
        long total = 0;
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m) || !(m.get("data") instanceof String data) || data.isEmpty()
                    || m.get("name") != null && !(m.get("name") instanceof String)
                    || m.get("mediaType") != null && !(m.get("mediaType") instanceof String)) {
                return fail("FILE_INVALID", "첨부 형식이 올바르지 않습니다.");
            }
            String name = (String) m.get("name");
            // 소문자로 맞춘다 — LLM 쪽은 "image/" 를 대소문자 구분해 본다
            String mediaType = m.get("mediaType") == null ? null : ((String) m.get("mediaType")).toLowerCase(java.util.Locale.ROOT);
            boolean image = mediaType != null && IMAGE_TYPES.contains(mediaType);
            if (!image && !isText(mediaType, name)) {
                return fail("FILE_TYPE_INVALID", "이미지(JPEG/PNG/GIF/WEBP) 또는 텍스트/로그 파일만 첨부 가능합니다.");
            }
            long size;
            if (data.length() / 4 * 3 - 2 > MAX_FILE_BYTES) return tooLarge();   // 풀기 전에 거른다
            try {
                size = Base64.getDecoder().decode(data).length;
            } catch (IllegalArgumentException e) {   // 내용은 남기지 않는다 — 호출자가 코드와 함께 기록한다
                return fail("FILE_INVALID", "첨부 내용을 읽을 수 없습니다.");
            }
            if (size > MAX_FILE_BYTES) return tooLarge();
            total += size;
            if (total > MAX_TOTAL_BYTES) {
                return fail("FILE_TOO_LARGE_TOTAL", "첨부 파일의 합계는 " + (MAX_TOTAL_BYTES >> 20) + "MB 이하여야 합니다.");
            }
            hasImage |= image;
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("name", name);
            f.put("mediaType", mediaType);
            f.put("data", data);
            f.put("size", size);
            out.add(f);
        }
        return new Parsed(out, hasImage, null, null);
    }

    private static Parsed tooLarge() {
        return fail("FILE_TOO_LARGE", "파일 크기는 5MB 이하여야 합니다.");
    }

    private static Parsed fail(String code, String error) {
        return new Parsed(List.of(), false, code, error);
    }

    /** 브라우저가 .log 등에 빈/octet-stream MIME 을 주는 경우가 많아 MIME 과 확장자를 함께 본다. 이미지 MIME 은 텍스트로 보지 않는다. */
    static boolean isText(String mediaType, String name) {
        String mt = mediaType == null ? "" : mediaType;
        if (mt.startsWith("image/")) return false;
        if (mt.startsWith("text/") || Set.of("application/json", "application/xml", "application/x-yaml",
                "application/yaml", "application/x-ndjson").contains(mt)) return true;
        if (name == null) return false;
        String n = name.toLowerCase(java.util.Locale.ROOT);
        return TEXT_EXTENSIONS.stream().anyMatch(n::endsWith);
    }
}
