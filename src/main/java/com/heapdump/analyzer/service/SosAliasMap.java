package com.heapdump.analyzer.service;

import com.heapdump.analyzer.model.SosReportResult;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * LLM 으로 보내기 전에 호스트명·IP·MAC·계정명을 별칭으로 바꾸고, 응답은 되돌린다(2026-12-23).
 *
 * <p>LLM Guard 내장 규칙에는 호스트명·IP 가 없고, 분석 프롬프트는 전송 전 자체 점검을 받지 않는다(출력만 가린다).
 * sosreport 는 인프라 식별 정보가 본문 그 자체라 프롬프트를 만드는 쪽에서 직접 바꾼다. 순수 함수 묶음 — 상태는 이 객체 안에만 있다.
 *
 * <p>IP·MAC 은 본문에서 <b>모양으로</b> 찾아 바꾸고(개요에 없던 주소도 잡힌다), 호스트명·계정명은 결과에서 알아낸 값만 바꾼다
 * (모양으로는 일반 단어와 구분할 수 없다). 시스템 계정(root 등)은 진단에 필요하고 식별 정보가 아니라 그대로 둔다.
 */
public final class SosAliasMap {

    private static final Pattern IPV4 = Pattern.compile("(?<![\\d.])((?:25[0-5]|2[0-4]\\d|1?\\d?\\d)(?:\\.(?:25[0-5]|2[0-4]\\d|1?\\d?\\d)){3})(?![\\d.])");
    private static final Pattern MAC = Pattern.compile("(?<![0-9A-Fa-f:])([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5})(?![0-9A-Fa-f:])");
    private static final Pattern IPV6 = Pattern.compile("(?<![0-9A-Fa-f:])((?:[0-9A-Fa-f]{1,4}:){3,7}[0-9A-Fa-f]{1,4}|(?:[0-9A-Fa-f]{1,4}:){1,6}:[0-9A-Fa-f]{1,4})(?![0-9A-Fa-f:])");

    private static final java.util.Set<String> SYSTEM_USERS = java.util.Set.of(
            "root", "bin", "daemon", "adm", "lp", "sync", "shutdown", "halt", "mail", "operator", "games", "ftp", "nobody",
            "dbus", "polkitd", "systemd+", "rpc", "rpcuser", "chrony", "sshd", "postfix", "tss", "rtkit", "avahi", "colord",
            "gdm", "libstor+", "apache", "nginx", "mysql", "postgres", "oracle", "tomcat", "USER");

    /** 원래 값 → 별칭. */
    private final Map<String, String> forward = new LinkedHashMap<>();
    private final Map<String, Integer> counters = new LinkedHashMap<>();
    /** 모양이 아니라 이름으로 찾는 값(호스트명·계정) — 긴 것부터 바꾼다. */
    private final List<String> names = new ArrayList<>();

    public static SosAliasMap from(SosReportResult r) {
        SosAliasMap m = new SosAliasMap();
        if (r == null) return m;
        SosReportResult.Overview o = r.getOverview();
        m.name(o.getFqdn(), "HOST");
        m.name(o.getHostname(), "HOST");
        if (o.getHostname() != null && o.getHostname().indexOf('.') > 0) m.name(o.getHostname().substring(0, o.getHostname().indexOf('.')), "HOST");
        for (SosReportResult.Proc p : r.getTopProcs()) {
            String u = p.getUser();
            if (u != null && !SYSTEM_USERS.contains(u)) m.name(u, "USER");
        }
        m.names.sort(Comparator.comparingInt(String::length).reversed());
        return m;
    }

    private void name(String value, String kind) {
        if (value == null) return;
        String v = value.trim();
        if (v.length() < 3 || forward.containsKey(v)) return;
        forward.put(v, next(kind));
        names.add(v);
    }

    private String next(String kind) {
        int n = counters.merge(kind, 1, Integer::sum);
        return kind + "_" + n;
    }

    /** 별칭으로 바꾼 문자열. */
    public String mask(String s) {
        if (s == null || s.isEmpty()) return s;
        String out = replaceShape(s, MAC, "MAC");
        out = replaceShape(out, IPV4, "IP");
        out = replaceShape(out, IPV6, "IP6");
        for (String n : names) out = replaceWord(out, n, forward.get(n));
        return out;
    }

    private String replaceShape(String s, Pattern p, String kind) {
        Matcher m = p.matcher(s);
        StringBuilder sb = null;
        while (m.find()) {
            String v = m.group(1);
            if (kind.equals("IP") && (v.startsWith("127.") || v.equals("0.0.0.0") || v.startsWith("255."))) continue;
            if (kind.equals("MAC") && (v.equals("00:00:00:00:00:00") || v.equalsIgnoreCase("ff:ff:ff:ff:ff:ff"))) continue;
            if (kind.equals("IP6") && looksLikeTime(v)) continue;
            if (sb == null) sb = new StringBuilder();
            String alias = forward.computeIfAbsent(v, k -> next(kind));
            m.appendReplacement(sb, Matcher.quoteReplacement(alias));
        }
        if (sb == null) return s;
        m.appendTail(sb);
        return sb.toString();
    }

    /** {@code 22:03:35} 같은 시각이 IPv6 모양에 걸리지 않게 — 16진 문자가 없고 조각이 3개 이하면 시각으로 본다. */
    private static boolean looksLikeTime(String v) {
        if (v.contains("::")) return false;
        String[] p = v.split(":");
        if (p.length > 4) return false;
        for (String x : p) if (!x.matches("\\d{1,2}")) return false;
        return true;
    }

    /** 단어 경계에서만 바꾼다 — 호스트명이 다른 단어의 일부일 때 건드리지 않는다. */
    private static String replaceWord(String s, String word, String alias) {
        int from = 0, i;
        StringBuilder sb = null;
        while ((i = s.indexOf(word, from)) >= 0) {
            int e = i + word.length();
            boolean left = i == 0 || !isWordChar(s.charAt(i - 1));
            boolean right = e >= s.length() || !isWordChar(s.charAt(e));
            if (left && right) {
                if (sb == null) sb = new StringBuilder();
                sb.append(s, from, i).append(alias);
                from = e;
            } else {
                if (sb == null) sb = new StringBuilder();
                sb.append(s, from, i + 1);
                from = i + 1;
            }
        }
        if (sb == null) return s;
        sb.append(s, from, s.length());
        return sb.toString();
    }

    private static boolean isWordChar(char c) { return Character.isLetterOrDigit(c) || c == '_' || c == '-'; }

    /** 별칭을 원래 값으로 되돌린다(LLM 응답용). 긴 별칭부터 — {@code IP_1} 이 {@code IP_10} 을 먼저 먹지 않게. */
    public String unmask(String s) {
        if (s == null || s.isEmpty() || forward.isEmpty()) return s;
        List<Map.Entry<String, String>> es = new ArrayList<>(forward.entrySet());
        es.sort((a, b) -> b.getValue().length() - a.getValue().length());
        String out = s;
        for (Map.Entry<String, String> e : es) out = replaceWord(out, e.getValue(), e.getKey());
        return out;
    }

    /** 응답 맵의 문자열 값을 모두 되돌린다(목록·중첩 맵 포함). */
    @SuppressWarnings("unchecked")
    public Object unmaskDeep(Object v) {
        if (v instanceof String s) return unmask(s);
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) out.put(String.valueOf(e.getKey()), unmaskDeep(e.getValue()));
            return out;
        }
        if (v instanceof List<?> l) {
            List<Object> out = new ArrayList<>(l.size());
            for (Object o : l) out.add(unmaskDeep(o));
            return out;
        }
        return v;
    }

    public int size() { return forward.size(); }
}
