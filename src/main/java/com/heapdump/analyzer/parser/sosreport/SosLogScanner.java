package com.heapdump.analyzer.parser.sosreport;

import com.heapdump.analyzer.model.SosReportResult;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;

/**
 * 로그를 한 번 훑어 시그니처별 건수·처음/마지막 시각·근거 줄을 모은다.
 *
 * <p>같은 사건이 여러 로그에 겹쳐 적힌다(커널 메시지는 messages·dmesg·journal 에 모두 있다). 합치면 두세 배로 세므로
 * <b>출처별로 따로 세고</b> 소견은 건수가 가장 많은 출처 하나를 쓴다.
 */
public final class SosLogScanner {

    public static final int MAX_SAMPLES = 8;
    public static final int MAX_LINE = 2048;

    /** 진행 콜백 — 시간 초과·취소면 {@link SosException} 을 던진다. */
    public interface Checkpoint { void check(); }

    /** 출처별 집계. */
    static final class Stat {
        final String code, source;
        int count;
        String first, last, firstFile;
        final List<String> samples = new ArrayList<>();
        final Map<String, Integer> victims = new LinkedHashMap<>();
        Stat(String code, String source) { this.code = code; this.source = source; }
    }

    private final SosTree tree;
    private final Checkpoint checkpoint;
    private final long maxChars;
    private final Map<String, Stat> stats = new LinkedHashMap<>();
    private long chars;
    private int files;
    private boolean truncated;
    int avcDenied;
    final Map<String, Integer> avcComm = new LinkedHashMap<>();
    final List<String> avcSamples = new ArrayList<>();
    String avcFile;
    /** 읽다가 실패한 로그 파일 — 수집 소견에 적는다. */
    final List<String> unreadable = new ArrayList<>();

    public SosLogScanner(SosTree tree, Checkpoint checkpoint, long maxChars) {
        this.tree = tree;
        this.checkpoint = checkpoint;
        this.maxChars = maxChars;
    }

    public void scanAll() {
        // messages — 회전본 포함(messages, messages-20261220, messages.20261220, messages.1, *.gz)
        List<String> msgs = new ArrayList<>();
        for (String n : tree.list("var/log")) if (n.equals("messages") || n.startsWith("messages-") || n.startsWith("messages.")) msgs.add("var/log/" + n);
        for (String f : msgs) scan(f, "messages");
        String dmesg = tree.first("sos_commands/kernel/dmesg", "sos_commands/kernel/dmesg_-T", "var/log/dmesg", "dmesg");
        if (dmesg != null) scan(dmesg, "dmesg");
        // journal 은 messages 가 없을 때만 — 같은 내용이라 시간만 든다
        if (msgs.isEmpty()) {
            for (String n : tree.list("sos_commands/logs")) {
                if (n.startsWith("journalctl_--no-pager") && !n.contains("disk-usage")) scan("sos_commands/logs/" + n, "journal");
            }
        }
        scanAudit();
    }

    private void scan(String rel, String source) {
        if (truncated) return;
        try (InputStream in = tree.open(rel)) {
            if (in == null) return;
            files++;
            try (SosLineReader lr = new SosLineReader(in, MAX_LINE)) {
                String l;
                int n = 0;
                long before = 0;
                while ((l = lr.readLine()) != null) {
                    if ((++n & 0x3fff) == 0) {
                        checkpoint.check();
                        chars += lr.chars() - before;
                        before = lr.chars();
                        if (chars > maxChars) { truncated = true; break; }
                    }
                    if (l.length() < 12) continue;
                    match(l, rel, source);
                }
                chars += lr.chars() - before;
            }
        } catch (IOException e) {
            // 손상된 gz 조각 등 — 그 파일만 건너뛰고 센다
            unreadable.add(rel);
        }
    }

    private void match(String l, String rel, String source) {
        for (SosRules.LogSig sig : SosRules.LOG_SIGS) {
            boolean hit = false;
            for (String needle : sig.needles()) {
                if (l.contains(needle)) { hit = true; break; }
            }
            if (!hit) continue;
            if (benign(sig.code(), l)) continue;
            Stat s = stats.computeIfAbsent(sig.code() + "|" + source, k -> new Stat(sig.code(), source));
            s.count++;
            String ts = timestamp(l);
            if (s.first == null) { s.first = ts; s.firstFile = rel; }
            s.last = ts;
            if (s.samples.size() < MAX_SAMPLES) s.samples.add(SosOverviewParser.cut(l, 300));
            if (sig.code().equals("OOM_KILLER")) {
                Matcher m = SosRules.OOM_VICTIM.matcher(l);
                if (m.find()) s.victims.merge(m.group(2), 1, Integer::sum);
            }
            return;   // 한 줄은 한 시그니처에만 센다(목록 순서 = 우선순위)
        }
    }

    /** 시그니처에 걸리지만 장애가 아닌 줄. */
    static boolean benign(String code, String l) {
        if (code.equals("IO_ERROR")) {
            // 빈 CD-ROM·플로피 장치를 읽으려다 나는 오류는 흔하고 무해하다
            return l.contains("dev sr") || l.contains("dev fd") || l.contains("(sr0)") || l.contains(" sr0:") || l.contains("fd0");
        }
        if (code.equals("NIC_LINK_DOWN")) return l.contains("virbr") || l.contains("docker") || l.contains("veth");
        if (code.equals("MCE")) return l.contains("mcelog.service") || l.contains("Starting") || l.contains("Started");
        return false;
    }

    /** 줄 머리의 시각 — syslog({@code Dec 20 00:00:01})·ISO·dmesg({@code [  12.345]}). 못 찾으면 null. */
    static String timestamp(String l) {
        if (l.length() >= 15 && l.charAt(3) == ' ' && l.charAt(9) == ':' && l.charAt(12) == ':') return l.substring(0, 15);
        if (l.length() >= 19 && l.charAt(4) == '-' && l.charAt(7) == '-' && (l.charAt(10) == 'T' || l.charAt(10) == ' ')) return l.substring(0, 19);
        if (l.charAt(0) == '[') {
            int e = l.indexOf(']');
            if (e > 0 && e < 40) return l.substring(0, e + 1);
        }
        return null;
    }

    private void scanAudit() {
        String rel = tree.first("var/log/audit/audit.log");
        if (rel == null || truncated) return;
        avcFile = rel;
        try (InputStream in = tree.open(rel)) {
            if (in == null) return;
            files++;
            try (SosLineReader lr = new SosLineReader(in, MAX_LINE)) {
                String l;
                int n = 0;
                while ((l = lr.readLine()) != null) {
                    if ((++n & 0x3fff) == 0) checkpoint.check();
                    if (!l.contains("avc:") || !l.contains("denied")) continue;
                    avcDenied++;
                    int i = l.indexOf("comm=\"");
                    if (i >= 0) {
                        int e = l.indexOf('"', i + 6);
                        if (e > i && avcComm.size() < 200) avcComm.merge(l.substring(i + 6, e), 1, Integer::sum);
                    }
                    if (avcSamples.size() < MAX_SAMPLES) avcSamples.add(SosOverviewParser.cut(l, 300));
                }
                chars += lr.chars();
            }
        } catch (IOException e) {
            unreadable.add(rel);
        }
    }

    /** 코드별로 건수가 가장 많은 출처 하나. */
    public Map<String, Stat> best() {
        Map<String, Stat> out = new LinkedHashMap<>();
        for (Stat s : stats.values()) {
            Stat cur = out.get(s.code);
            if (cur == null || s.count > cur.count) out.put(s.code, s);
        }
        return out;
    }

    public void fill(SosReportResult r) {
        for (Stat s : stats.values()) {
            SosReportResult.LogStat ls = new SosReportResult.LogStat();
            ls.setCode(s.code);
            ls.setSource(s.source);
            ls.setCount(s.count);
            ls.setFirst(s.first);
            ls.setLast(s.last);
            r.getLogStats().add(ls);
        }
        SosReportResult.Diagnostics d = r.getDiagnostics();
        d.setLogBytes(chars);
        d.setLogFiles(files);
        d.setLogTruncated(truncated);
    }
}
