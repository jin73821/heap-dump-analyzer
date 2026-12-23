package com.heapdump.analyzer.parser.sosreport;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 테스트용 가짜 sosreport 아카이브를 코드로 만든다.
 *
 * <p>⚠ 실제 sosreport 는 호스트명·IP·계정이 들어 있어 이 저장소(public)에 넣지 않는다 — 픽스처는 전부 여기서 만든 값이다
 * (호스트 {@code web01.example.com}, 주소는 문서용 대역 192.0.2.0/24).
 */
public final class SosFixtures {

    private SosFixtures() {}

    public static final String ROOT = "sosreport-web01-2026-12-01-abcdefg";

    /** tar 엔트리 목록을 쌓는 빌더. 경로는 최상위 디렉토리를 뺀 상대 경로로 준다. */
    public static final class Tar {
        private final ByteArrayOutputStream bos = new ByteArrayOutputStream();
        private final TarArchiveOutputStream tar;
        private final String root;

        public Tar() { this(ROOT); }

        public Tar(String root) {
            this.root = root;
            this.tar = new TarArchiveOutputStream(bos);
            this.tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            this.tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX);
        }

        private String name(String rel) { return root == null || root.isEmpty() ? rel : root + "/" + rel; }

        public Tar file(String rel, String body) throws IOException { return file(rel, body.getBytes(StandardCharsets.UTF_8)); }

        public Tar file(String rel, byte[] body) throws IOException {
            TarArchiveEntry e = new TarArchiveEntry(name(rel));
            e.setSize(body.length);
            tar.putArchiveEntry(e);
            tar.write(body);
            tar.closeArchiveEntry();
            return this;
        }

        /** 이름을 그대로 넣는다(최상위 디렉토리를 붙이지 않음) — 경로 탈출 검사용. */
        public Tar raw(String fullName, String body) throws IOException {
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            TarArchiveEntry e = new TarArchiveEntry(fullName, true);
            e.setSize(b.length);
            tar.putArchiveEntry(e);
            tar.write(b);
            tar.closeArchiveEntry();
            return this;
        }

        public Tar dir(String rel) throws IOException {
            tar.putArchiveEntry(new TarArchiveEntry(name(rel) + "/"));
            tar.closeArchiveEntry();
            return this;
        }

        public Tar symlink(String rel, String target) throws IOException {
            TarArchiveEntry e = new TarArchiveEntry(name(rel), TarConstants.LF_SYMLINK);
            e.setLinkName(target);
            tar.putArchiveEntry(e);
            tar.closeArchiveEntry();
            return this;
        }

        public Tar fifo(String rel) throws IOException {
            tar.putArchiveEntry(new TarArchiveEntry(name(rel), TarConstants.LF_FIFO));
            tar.closeArchiveEntry();
            return this;
        }

        public byte[] tar() throws IOException {
            tar.close();
            return bos.toByteArray();
        }

        public byte[] gz() throws IOException { return wrap(tar(), true); }

        public byte[] xz() throws IOException { return wrap(tar(), false); }
    }

    private static byte[] wrap(byte[] tar, boolean gz) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (OutputStream c = gz ? new GzipCompressorOutputStream(out) : new XZCompressorOutputStream(out)) {
            c.write(tar);
        }
        return out.toByteArray();
    }

    /** 멀쩡한 서버의 기본 파일들. 같은 키를 {@code overrides} 에 주면 바꾸고, 값이 null 이면 뺀다. */
    public static Map<String, String> healthy() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("version.txt", "sosreport: 4.7.2\n");
        m.put("sos_commands/host/hostname", "web01\n");
        m.put("sos_commands/host/hostname_-f", "web01.example.com\n");
        m.put("etc/redhat-release", "Red Hat Enterprise Linux release 8.10 (Ootpa)\n");
        m.put("sos_commands/kernel/uname_-a", "Linux web01 4.18.0-553.el8_10.x86_64 #1 SMP Fri Mar 1 00:00:00 UTC 2026 x86_64 x86_64 x86_64 GNU/Linux\n");
        m.put("sos_commands/host/uptime", " 10:15:01 up 12 days,  3:04,  2 users,  load average: 0.30, 0.20, 0.10\n");
        m.put("sos_commands/date/date", "Tue Dec  1 10:15:01 KST 2026\n");
        m.put("sos_commands/processor/lscpu", "Architecture:        x86_64\nCPU(s):              4\nModel name:          Example CPU 2.4GHz\n");
        m.put("proc/meminfo", "MemTotal:        8000000 kB\nMemFree:         3000000 kB\nMemAvailable:    5000000 kB\nCached:          1500000 kB\n"
                + "SwapTotal:       2000000 kB\nSwapFree:        2000000 kB\nHugePages_Total:       0\nHugePages_Free:        0\n");
        m.put("proc/cmdline", "BOOT_IMAGE=/vmlinuz-4.18.0-553.el8_10.x86_64 root=/dev/mapper/rhel-root ro crashkernel=auto\n");
        m.put("proc/sys/kernel/tainted", "0\n");
        m.put("sys/kernel/mm/transparent_hugepage/enabled", "always madvise [never]\n");
        m.put("sos_commands/filesys/df_-al_-x_autofs",
                "Filesystem                1K-blocks     Used Available Use% Mounted on\n"
              + "/dev/mapper/rhel-root      52403200 20961280  31441920  40% /\n"
              + "/dev/sda1                   1038336   254464    783872  25% /boot\n"
              + "tmpfs                       4000000        0   4000000   0% /dev/shm\n");
        m.put("sos_commands/process/ps_auxwww",
                "USER         PID %CPU %MEM    VSZ   RSS TTY      STAT START   TIME COMMAND\n"
              + "root           1  0.0  0.1 175000 12000 ?        Ss   Nov19   0:10 /usr/lib/systemd/systemd\n"
              + "appuser     4242  3.5 20.0 6000000 1600000 ?     Sl   Nov19  90:00 /usr/bin/java -Xmx1g -jar app.jar\n");
        m.put("sos_commands/systemd/systemctl_list-units_--failed", "0 loaded units listed.\n");
        m.put("sos_commands/networking/ip_-o_addr", "2: eth0    inet 192.0.2.10/24 brd 192.0.2.255 scope global eth0\\       valid_lft forever preferred_lft forever\n");
        m.put("var/log/messages", "Dec  1 10:00:01 web01 systemd[1]: Started Session 1 of user appuser.\n");
        return m;
    }

    /** {@link #healthy()} 에 덮어쓴 내용으로 tar 를 만든다. 루트의 바로가기 링크 {@code hostname}·{@code uptime} 도 넣는다. */
    public static Tar tarOf(Map<String, String> overrides) throws IOException {
        Map<String, String> m = healthy();
        if (overrides != null) {
            for (Map.Entry<String, String> e : overrides.entrySet()) {
                if (e.getValue() == null) m.remove(e.getKey()); else m.put(e.getKey(), e.getValue());
            }
        }
        Tar t = new Tar();
        t.dir("sos_commands");
        for (Map.Entry<String, String> e : m.entrySet()) t.file(e.getKey(), e.getValue());
        t.symlink("hostname", "sos_commands/host/hostname");
        t.symlink("uptime", "sos_commands/host/uptime");
        return t;
    }
}
