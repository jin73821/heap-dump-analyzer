package com.heapdump.analyzer.parser.sosreport;

import com.heapdump.analyzer.model.SosReportResult;
import com.heapdump.analyzer.util.SafeArchive;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link SosReportResult} ↔ JSON(Jackson 3)과 엔트리 색인 JSON. 결과 상한(4MB)을 넘으면 xsos 원문 → 프로세스·NIC 표 순으로 줄인다.
 * <b>소견·KPI 는 줄이지 않는다.</b>
 */
public final class SosResultCodec {

    private SosResultCodec() {}

    public static final int MAX_JSON_BYTES = 4 * 1024 * 1024;

    private static final JsonMapper MAPPER = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .build();

    public static String toJson(SosReportResult r) { return MAPPER.writeValueAsString(r); }

    public static String toJsonCapped(SosReportResult r) { return toJsonCapped(r, MAX_JSON_BYTES); }

    public static String toJsonCapped(SosReportResult r, int maxBytes) {
        String s = toJson(r);
        for (int step = 0; size(s) > maxBytes && step < 4; step++) {
            switch (step) {
                case 0 -> {
                    if (r.getXsos() != null && r.getXsos().getText() != null) {
                        String t = r.getXsos().getText();
                        r.getXsos().setText(t.substring(0, Math.min(t.length(), 32 * 1024)));
                        r.getXsos().setTruncated(true);
                    }
                }
                case 1 -> { trim(r.getTopProcs(), 5); trim(r.getNics(), 16); trim(r.getLogStats(), 20); }
                case 2 -> { if (r.getXsos() != null) r.getXsos().setText(null); trim(r.getFilesystems(), 30); }
                default -> { for (SosReportResult.Finding f : r.getFindings()) if (f.getBasis() != null) trim(f.getBasis(), 2); }
            }
            s = toJson(r);
        }
        return s;
    }

    private static void trim(List<?> l, int max) {
        while (l.size() > max) l.remove(l.size() - 1);
    }

    public static SosReportResult fromJson(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return MAPPER.readValue(json, SosReportResult.class);
        } catch (RuntimeException e) { // JacksonException 은 unchecked
            return null;
        }
    }

    private static int size(String s) { return s.getBytes(StandardCharsets.UTF_8).length; }

    // ── 엔트리 색인 ─────────────────────────────────────────────

    /** {@code {"root":…,"truncated":bool,"entries":[[path,size,"f"],[path,0,"l",target],…]}} */
    public static String indexToJson(SafeArchive.Report rep) {
        List<List<Object>> rows = new ArrayList<>(rep.index.size());
        for (SafeArchive.Entry e : rep.index) {
            List<Object> row = new ArrayList<>(4);
            row.add(e.path());
            row.add(e.size());
            row.add(String.valueOf(e.type()));
            if (e.link() != null) row.add(e.link());
            rows.add(row);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("root", rep.root);
        m.put("truncated", rep.indexTruncated);
        m.put("entries", rows);
        return MAPPER.writeValueAsString(m);
    }

    /** 색인 JSON → 엔트리 목록. 읽을 수 없으면 빈 목록. */
    public static List<SafeArchive.Entry> indexFromJson(String json) {
        List<SafeArchive.Entry> out = new ArrayList<>();
        if (json == null || json.isBlank()) return out;
        try {
            tools.jackson.databind.JsonNode root = MAPPER.readTree(json);
            for (tools.jackson.databind.JsonNode row : root.path("entries")) {
                if (!row.isArray() || row.size() < 3) continue;
                String type = row.get(2).asString("");
                if (type.isEmpty()) continue;
                out.add(new SafeArchive.Entry(row.get(0).asString(""), row.get(1).asLong(0), type.charAt(0),
                        row.size() > 3 ? row.get(3).asString(null) : null));
            }
        } catch (RuntimeException e) {
            return new ArrayList<>();
        }
        return out;
    }
}
