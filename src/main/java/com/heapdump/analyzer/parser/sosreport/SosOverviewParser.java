package com.heapdump.analyzer.parser.sosreport;

import com.heapdump.analyzer.model.SosReportResult;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 시스템 개요 — 풀어 놓은 트리의 명령 출력·/proc 사본에서 값을 읽는다. sos 판·RHEL 판마다 파일 이름이 달라
 * 후보를 차례로 본다. 없는 자료는 비워 두고 {@code diagnostics.missing} 에 적는다(값을 지어내지 않는다).
 */
public final class SosOverviewParser {

    private SosOverviewParser() {}

    private static final Pattern LOAD = Pattern.compile("load averages?:\\s*([0-9.]+),?\\s+([0-9.]+),?\\s+([0-9.]+)");
    private static final Pattern UP_DAYS = Pattern.compile("up\\s+(\\d+)\\s+days?,\\s*");
    private static final Pattern UP_HM = Pattern.compile("(\\d+):(\\d+)");
    private static final Pattern UP_MIN = Pattern.compile("(\\d+)\\s+min");
    private static final Pattern UP_HRS = Pattern.compile("(\\d+)\\s+hrs?");

    public static void parse(SosTree t, SosReportResult r) {
        SosReportResult.Overview o = r.getOverview();
        List<String> missing = r.getDiagnostics().getMissing();

        String ver = t.firstLine("version.txt");
        if (ver != null) r.getMeta().setSosVersion(ver.replaceFirst("^sosreport:\\s*", ""));

        // 호스트
        o.setHostname(t.firstLine(first(t, missing, "hostname", "sos_commands/host/hostname", "sos_commands/general/hostname", "hostname", "etc/hostname")));
        String fqdn = t.firstLine(t.first("sos_commands/host/hostname_-f", "sos_commands/general/hostname_-f"));
        if (fqdn != null && !fqdn.equals(o.getHostname()) && fqdn.indexOf(' ') < 0) o.setFqdn(fqdn);

        // OS·커널
        Map<String, String> hc = keyValues(t.lines(nvl(t.first("sos_commands/host/hostnamectl_status", "sos_commands/systemd/hostnamectl_status")), SosTree.SMALL), ':');
        String rel = t.firstLine(t.first("etc/redhat-release", "etc/system-release", "etc/rocky-release", "etc/centos-release", "etc/oracle-release"));
        if (rel == null) {
            for (String l : t.lines(nvl(t.first("etc/os-release", "usr/lib/os-release")), SosTree.SMALL)) {
                if (l.startsWith("PRETTY_NAME=")) rel = l.substring(12).replace("\"", "").trim();
            }
        }
        if (rel == null) rel = hc.get("Operating System");
        if (rel == null) missing.add("OS 릴리스");
        o.setOsRelease(rel);
        o.setVirtualization(hc.get("Virtualization"));

        String uname = t.firstLine(first(t, missing, "커널(uname)", "sos_commands/kernel/uname_-a", "uname"));
        if (uname != null) {
            String[] p = uname.split("\\s+");
            if (p.length >= 3) o.setKernel(p[2]);
            for (String a : new String[]{"x86_64", "aarch64", "ppc64le", "s390x"}) if (uname.contains(" " + a)) { o.setArch(a); break; }
        } else if (hc.get("Kernel") != null) {
            o.setKernel(hc.get("Kernel").replaceFirst("^Linux\\s+", ""));
        }
        String cmd = t.firstLine("proc/cmdline");
        if (cmd != null) o.setCmdline(cut(cmd, 600));

        // 하드웨어
        String dmi = t.text(nvl(t.first("sos_commands/hardware/dmidecode", "dmidecode")), SosTree.SMALL);
        if (dmi != null) {
            String man = after(dmi, "Manufacturer:"), prod = after(dmi, "Product Name:");
            if (man != null || prod != null) o.setHardware(cut((nvl(man) + " " + nvl(prod)).trim(), 200));
        }

        // 가동 시간·부하
        String up = t.firstLine(first(t, missing, "uptime", "sos_commands/host/uptime", "sos_commands/general/uptime", "uptime"));
        if (up != null) {
            o.setUptime(up);
            Matcher m = LOAD.matcher(up);
            if (m.find()) {
                o.setLoad1(dbl(m.group(1)));
                o.setLoad5(dbl(m.group(2)));
                o.setLoad15(dbl(m.group(3)));
            }
            o.setUptimeMinutes(uptimeMinutes(up));
        }
        String date = t.firstLine(t.first("sos_commands/date/date", "sos_commands/general/date", "date"));
        if (date != null && !date.contains(":") ) date = null;
        o.setCollectedAt(date);
        for (String l : t.lines(nvl(t.first("sos_commands/systemd/timedatectl", "date")), SosTree.SMALL)) {
            String s = l.trim();
            if (s.startsWith("Time zone:")) o.setTimezone(s.substring(10).trim());
        }

        // CPU
        Map<String, String> lscpu = keyValues(t.lines(nvl(t.first("sos_commands/processor/lscpu")), SosTree.SMALL), ':');
        Integer cpus = intOrNull(lscpu.get("CPU(s)"));
        String model = lscpu.get("Model name");
        if (cpus == null) {
            int n = 0;
            for (String l : t.lines("proc/cpuinfo", SosTree.MEDIUM)) {
                if (l.startsWith("processor")) n++;
                else if (model == null && l.startsWith("model name")) model = l.substring(l.indexOf(':') + 1).trim();
            }
            if (n > 0) cpus = n;
        }
        if (cpus == null) missing.add("CPU 수");
        o.setCpuCount(cpus);
        o.setCpuModel(model);

        // 메모리
        Map<String, String> mi = keyValues(t.lines("proc/meminfo", SosTree.SMALL), ':');
        if (mi.isEmpty()) missing.add("proc/meminfo");
        o.setMemTotalKb(kb(mi.get("MemTotal")));
        o.setMemFreeKb(kb(mi.get("MemFree")));
        o.setMemAvailableKb(kb(mi.get("MemAvailable")));
        o.setCachedKb(kb(mi.get("Cached")));
        o.setSwapTotalKb(kb(mi.get("SwapTotal")));
        o.setSwapFreeKb(kb(mi.get("SwapFree")));
        o.setHugePagesTotal(kb(mi.get("HugePages_Total")));
        o.setHugePagesFree(kb(mi.get("HugePages_Free")));
        if (o.getMemAvailableKb() == null && o.getMemFreeKb() != null) {
            // RHEL 6 이하에는 MemAvailable 이 없다 — free + buffers + cached 로 어림한다
            long b = nz(kb(mi.get("Buffers"))), c = nz(o.getCachedKb());
            o.setMemAvailableKb(o.getMemFreeKb() + b + c);
        }
        String thp = t.firstLine("sys/kernel/mm/transparent_hugepage/enabled");
        if (thp != null) {
            Matcher m = Pattern.compile("\\[(\\w+)]").matcher(thp);
            o.setThp(m.find() ? m.group(1) : thp);
        }

        // SELinux
        for (String l : t.lines(nvl(t.first("sos_commands/selinux/sestatus", "sos_commands/selinux/sestatus_-b")), SosTree.SMALL)) {
            if (l.startsWith("SELinux status:")) o.setSelinux(l.substring(15).trim());
            else if (l.startsWith("Current mode:")) o.setSelinux(l.substring(13).trim());
        }

        // 패키지
        List<String> rpms = t.lines(nvl(t.first("installed-rpms", "sos_commands/rpm/package-data")), SosTree.MEDIUM);
        if (!rpms.isEmpty()) {
            o.setPackageCount(rpms.size());
            List<String> kernels = new ArrayList<>();
            for (String l : rpms) {
                String name = l.split("\\s+", 2)[0];
                if (name.startsWith("kernel-") && Character.isDigit(name.charAt(7)) && kernels.size() < 10) kernels.add(name);
            }
            if (!kernels.isEmpty()) o.setKernelPackages(kernels);
        }

        // taint
        String taint = t.firstLine("proc/sys/kernel/tainted");
        if (taint != null) o.setTainted(taint);

        parseFilesystems(t, r, missing);
        parseNics(t, r);
        parseProcs(t, r, missing);
        parseFailedUnits(t, r);
    }

    // ── 파일시스템 ──────────────────────────────────────────────

    private static void parseFilesystems(SosTree t, SosReportResult r, List<String> missing) {
        String df = null;
        for (String n : t.list("sos_commands/filesys")) {
            if (n.startsWith("df_-al")) { df = "sos_commands/filesys/" + n; break; }
        }
        if (df == null) df = t.first("df");
        if (df == null) { missing.add("df"); return; }
        Map<String, SosReportResult.Filesystem> byMount = new LinkedHashMap<>();
        for (String l : joinWrapped(t.lines(df, SosTree.MEDIUM))) {
            String[] p = l.trim().split("\\s+");
            if (p.length < 6 || !isNum(p[1]) || !p[p.length - 1].startsWith("/")) continue;
            long size = lng(p[1]);
            if (size <= 0) continue;
            String dev = p[0];
            if (pseudo(dev, p[5])) continue;
            SosReportResult.Filesystem f = new SosReportResult.Filesystem();
            f.setDevice(dev);
            f.setSizeKb(size);
            f.setUsedKb(lng(p[2]));
            f.setAvailKb(lng(p[3]));
            f.setUsePct(pct(p[4]));
            f.setMount(join(p, 5));
            byMount.put(f.getMount(), f);
        }
        String dfi = null;
        for (String n : t.list("sos_commands/filesys")) {
            if (n.startsWith("df_-ali")) { dfi = "sos_commands/filesys/" + n; break; }
        }
        if (dfi != null) {
            for (String l : joinWrapped(t.lines(dfi, SosTree.MEDIUM))) {
                String[] p = l.trim().split("\\s+");
                // Filesystem Type Inodes IUsed IFree IUse% Mounted on
                if (p.length < 7 || !isNum(p[2])) continue;
                SosReportResult.Filesystem f = byMount.get(join(p, 6));
                if (f == null) continue;
                f.setType(p[1]);
                f.setInodePct(pct(p[5]));
            }
        }
        r.getFilesystems().addAll(byMount.values());
    }

    /** {@code df} 는 장치 이름이 길면 다음 줄로 넘긴다 — 숫자로 시작하는 줄을 앞줄에 붙인다. */
    private static List<String> joinWrapped(List<String> lines) {
        List<String> out = new ArrayList<>();
        for (String l : lines) {
            if (!out.isEmpty() && !l.isEmpty() && Character.isWhitespace(l.charAt(0)) && out.get(out.size() - 1).trim().indexOf(' ') < 0) {
                out.set(out.size() - 1, out.get(out.size() - 1).trim() + " " + l.trim());
            } else out.add(l);
        }
        return out;
    }

    private static boolean pseudo(String dev, String mount) {
        if (dev.startsWith("/dev/loop") || dev.startsWith("/dev/sr")) return true;
        if (dev.startsWith("/") || dev.contains(":") || dev.startsWith("//")) return false;   // 장치·NFS·CIFS
        return true;   // tmpfs·devtmpfs·overlay·cgroup …
    }

    // ── 네트워크 ────────────────────────────────────────────────

    private static final Pattern LINK_HEAD = Pattern.compile("^\\d+:\\s+([^:@\\s]+)[^:]*:\\s+<([^>]*)>.*?(?:state\\s+(\\S+))?.*$");

    private static void parseNics(SosTree t, SosReportResult r) {
        Map<String, SosReportResult.Nic> nics = new LinkedHashMap<>();
        List<String> ls = t.lines(nvl(t.first("sos_commands/networking/ip_-s_-d_link", "sos_commands/networking/ip_-s_link")), SosTree.MEDIUM);
        SosReportResult.Nic cur = null;
        for (int i = 0; i < ls.size(); i++) {
            String l = ls.get(i);
            Matcher m = LINK_HEAD.matcher(l);
            if (m.matches()) {
                cur = new SosReportResult.Nic();
                cur.setName(m.group(1));
                Matcher st = Pattern.compile("state\\s+(\\S+)").matcher(l);
                cur.setState(st.find() ? st.group(1) : null);
                nics.put(cur.getName(), cur);
                continue;
            }
            if (cur == null || i + 1 >= ls.size()) continue;
            String s = l.trim();
            if (s.startsWith("RX:") || s.startsWith("TX:")) {
                String[] head = s.split("\\s+"), val = ls.get(i + 1).trim().split("\\s+");
                // 머리말 "RX: bytes packets errors dropped …" ↔ 값 "124589 910 0 0 …"
                for (int k = 1; k < head.length && k - 1 < val.length; k++) {
                    if (!isNum(val[k - 1])) continue;
                    long v = lng(val[k - 1]);
                    boolean rx = s.startsWith("RX:");
                    if (head[k].equals("errors")) { if (rx) cur.setRxErrors(v); else cur.setTxErrors(v); }
                    else if (head[k].equals("dropped")) { if (rx) cur.setRxDropped(v); else cur.setTxDropped(v); }
                }
            }
        }
        // 주소 — "2: enp0s3    inet 192.168.56.10/24 brd …"
        for (String l : t.lines(nvl(t.first("sos_commands/networking/ip_-o_addr", "ip_addr")), SosTree.MEDIUM)) {
            String[] p = l.trim().split("\\s+");
            if (p.length < 4 || !(p[2].equals("inet") || p[2].equals("inet6"))) continue;
            if (p[3].startsWith("fe80:")) continue;
            SosReportResult.Nic n = nics.computeIfAbsent(p[1], k -> { SosReportResult.Nic x = new SosReportResult.Nic(); x.setName(k); return x; });
            if (n.getAddrs().size() < 8) n.getAddrs().add(p[3]);
        }
        int kept = 0;
        for (SosReportResult.Nic n : nics.values()) {
            if (kept++ >= 64) break;
            r.getNics().add(n);
        }
    }

    // ── 프로세스 ────────────────────────────────────────────────

    private static void parseProcs(SosTree t, SosReportResult r, List<String> missing) {
        String ps = t.first("sos_commands/process/ps_auxwww", "sos_commands/process/ps_auxwwwm", "ps");
        if (ps == null) { missing.add("ps"); return; }
        List<SosReportResult.Proc> all = new ArrayList<>();
        int zombies = 0;
        for (String l : t.lines(ps, SosTree.MEDIUM)) {
            String[] p = l.trim().split("\\s+", 11);
            // USER PID %CPU %MEM VSZ RSS TTY STAT START TIME COMMAND — 'm' 옵션의 스레드 줄은 PID 가 '-'
            if (p.length < 11 || !isNum(p[1])) continue;
            if (p[10].contains("<defunct>") || p[7].startsWith("Z")) zombies++;
            SosReportResult.Proc x = new SosReportResult.Proc();
            x.setUser(p[0]);
            x.setPid(p[1]);
            x.setCpu(nzd(dbl(p[2])));
            x.setMem(nzd(dbl(p[3])));
            x.setRssKb(isNum(p[5]) ? lng(p[5]) : 0);
            x.setCommand(cut(p[10], 200));
            all.add(x);
        }
        r.getOverview().setProcessCount(all.size());
        r.getOverview().setZombieCount(zombies);
        all.sort((a, b) -> Long.compare(b.getRssKb(), a.getRssKb()));
        List<SosReportResult.Proc> top = new ArrayList<>(all.subList(0, Math.min(10, all.size())));
        all.sort((a, b) -> Double.compare(b.getCpu(), a.getCpu()));
        for (SosReportResult.Proc x : all.subList(0, Math.min(5, all.size()))) {
            if (x.getCpu() > 0 && !top.contains(x)) top.add(x);
        }
        r.getTopProcs().addAll(top);
    }

    private static void parseFailedUnits(SosTree t, SosReportResult r) {
        String f = t.first("sos_commands/systemd/systemctl_list-units_--failed", "sos_commands/systemd/systemctl_list-units");
        if (f == null) return;
        for (String l : t.lines(f, SosTree.MEDIUM)) {
            String s = l.replace("●", " ").replace("*", " ").trim();
            String[] p = s.split("\\s+");
            // UNIT LOAD ACTIVE SUB DESCRIPTION
            if (p.length >= 4 && p[2].equals("failed") && r.getFailedUnits().size() < 50) r.getFailedUnits().add(p[0]);
        }
    }

    // ── 도우미 ──────────────────────────────────────────────────

    static Long uptimeMinutes(String up) {
        int i = up.indexOf(" up ");
        if (i < 0) return null;
        int j = up.indexOf(" user", i);
        String s = j > 0 ? up.substring(i, j) : up.substring(i);
        int cut = s.lastIndexOf(',');
        if (cut > 0) s = s.substring(0, cut);      // 뒤의 "2 users" 숫자 제거
        long min = 0;
        boolean any = false;
        Matcher d = UP_DAYS.matcher(s + ", ");
        if (d.find()) { min += Long.parseLong(d.group(1)) * 1440; any = true; s = s.substring(0, d.start()) + " " + s.substring(Math.min(s.length(), d.end())); }
        Matcher h = UP_HM.matcher(s);
        Matcher mm = UP_MIN.matcher(s);
        Matcher hr = UP_HRS.matcher(s);
        if (h.find()) { min += Long.parseLong(h.group(1)) * 60 + Long.parseLong(h.group(2)); any = true; }
        else if (mm.find()) { min += Long.parseLong(mm.group(1)); any = true; }
        else if (hr.find()) { min += Long.parseLong(hr.group(1)) * 60; any = true; }
        return any ? min : null;
    }

    private static String first(SosTree t, List<String> missing, String label, String... candidates) {
        String f = t.first(candidates);
        if (f == null) { missing.add(label); return ""; }
        return f;
    }

    static Map<String, String> keyValues(List<String> lines, char sep) {
        Map<String, String> m = new LinkedHashMap<>();
        for (String l : lines) {
            int i = l.indexOf(sep);
            if (i <= 0) continue;
            m.putIfAbsent(l.substring(0, i).trim(), l.substring(i + 1).trim());
        }
        return m;
    }

    private static String after(String text, String key) {
        int i = text.indexOf(key);
        if (i < 0) return null;
        int e = text.indexOf('\n', i);
        String v = text.substring(i + key.length(), e < 0 ? text.length() : e).trim();
        return v.isEmpty() ? null : v;
    }

    private static String join(String[] p, int from) {
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < p.length; i++) { if (i > from) sb.append(' '); sb.append(p[i]); }
        return sb.toString();
    }

    static Long kb(String v) {
        if (v == null) return null;
        String n = v.split("\\s+")[0];
        return isNum(n) ? Long.valueOf(lng(n)) : null;
    }

    static boolean isNum(String s) {
        if (s == null || s.isEmpty() || s.length() > 18) return false;
        for (int i = 0; i < s.length(); i++) if (!Character.isDigit(s.charAt(i))) return false;
        return true;
    }

    static long lng(String s) { return isNum(s) ? Long.parseLong(s) : 0; }

    static Integer pct(String s) {
        if (s == null || !s.endsWith("%")) return null;
        String n = s.substring(0, s.length() - 1);
        return isNum(n) ? Integer.valueOf((int) Math.min(1000, lng(n))) : null;
    }

    static Integer intOrNull(String s) { return isNum(s) ? Integer.valueOf((int) Math.min(Integer.MAX_VALUE, lng(s))) : null; }

    static Double dbl(String s) {
        try {
            return s == null ? null : Double.valueOf(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static double nzd(Double d) { return d == null ? 0 : d; }
    private static long nz(Long l) { return l == null ? 0 : l; }
    private static String nvl(String s) { return s == null ? "" : s; }
    static String cut(String s, int max) { return s == null || s.length() <= max ? s : s.substring(0, max) + "…"; }
}
