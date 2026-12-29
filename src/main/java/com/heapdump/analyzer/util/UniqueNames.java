package com.heapdump.analyzer.util;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 같은 이름의 파일이 이미 있을 때 쓸 이름 — {@code 이름_yyyyMMddHHmmss.확장자} (2026-12-23, v2.8.1).
 *
 * <p>업로드(힙·코어·실행 파일·GC 로그·스레드 덤프·sosreport)와 원격 전송이 모두 이 규칙 하나를 쓴다.
 * 같은 초에 또 겹치면 {@code _2}, {@code _3} … 을 덧붙인다.
 *
 * <p>⚠ 시각은 <b>확장자 묶음 전체</b> 앞에 넣는다. 마지막 점 앞에 넣으면 {@code a.tar_2026….xz} 가 되어 sosreport 확장자 검사에,
 * {@code a.hprof_2026….gz} 는 힙 덤프 확장자 검사에 걸린다.
 */
public final class UniqueNames {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    /** 파일시스템의 이름 한 조각 상한(바이트). */
    private static final int MAX_NAME_BYTES = 255;

    private static final Pattern COMPRESSED = Pattern.compile("\\.(gz|xz|bz2|zst)$", Pattern.CASE_INSENSITIVE);
    /** 회전 로그 — {@code gc.log.3}, {@code gc.log.1.current}. 네 자리부터는 pid 로 보고 회전 번호로 치지 않는다. */
    private static final Pattern ROTATED = Pattern.compile("\\.(log|out|txt)(\\.\\d{1,3})?(\\.current)?$", Pattern.CASE_INSENSITIVE);

    /** 커널 코어({@code core.1234}·{@code core.java.1234}) — 끝의 숫자는 pid 라 확장자로 떼지 않는다. 떼면 {@code core.} 으로 시작하지 않게 된다. */
    private static final Pattern CORE_PID = Pattern.compile("^core\\.(.*\\.)?\\d+$", Pattern.CASE_INSENSITIVE);

    private UniqueNames() {}

    /** 쓸 수 있으면 {@code filename} 그대로, 이미 쓰이면 시각을 붙인 이름. */
    public static String unique(String filename, LocalDateTime now, Predicate<String> busy) {
        return busy.test(filename) ? timestamped(filename, now, busy) : filename;
    }

    /** 시각을 붙인 이름 중 비어 있는 것. {@code filename} 자체가 비어 있는지는 보지 않는다. */
    public static String timestamped(String filename, LocalDateTime now, Predicate<String> busy) {
        String ext = extensionOf(filename);
        String base = filename.substring(0, filename.length() - ext.length());
        String stamp = "_" + now.format(TS);
        String candidate = join(base, stamp, ext);
        for (int n = 2; busy.test(candidate); n++) candidate = join(base, stamp + "_" + n, ext);
        return candidate;
    }

    /** 시각 뒤에 그대로 남길 확장자 묶음({@code .hprof.gz}·{@code .tar.xz}·{@code .log.3}). 없으면 빈 문자열. */
    static String extensionOf(String filename) {
        if (CORE_PID.matcher(filename).matches()) return "";
        String rest = filename, tail = "";
        Matcher z = COMPRESSED.matcher(rest);
        if (z.find() && z.start() > 0) {
            tail = rest.substring(z.start());
            rest = rest.substring(0, z.start());
        }
        Matcher r = ROTATED.matcher(rest);
        int at = r.find() ? r.start() : rest.lastIndexOf('.');
        return at > 0 ? rest.substring(at) + tail : tail;   // 앞자리 점(.core)은 확장자가 아니다
    }

    /** 이름이 파일시스템 상한을 넘으면 앞부분을 줄인다 — 시각과 확장자는 지킨다. */
    private static String join(String base, String stamp, String ext) {
        int room = MAX_NAME_BYTES - bytes(stamp) - bytes(ext);
        while (!base.isEmpty() && bytes(base) > room) base = base.substring(0, base.offsetByCodePoints(base.length(), -1));
        return base + stamp + ext;
    }

    private static int bytes(String s) { return s.getBytes(StandardCharsets.UTF_8).length; }

    // ── 저장소별 '이미 쓰이는 이름' ─────────────────────────────

    /** 같은 이름의 파일이 있다. */
    public static Predicate<String> inDir(File dir) {
        return n -> new File(dir, n).exists();
    }

    /**
     * 힙 덤프 저장소 — {@code X} 와 {@code X.gz} 는 목록·분석에서 같은 덤프다. 둘이 함께 있으면 기동 시 정리와 분석 시작이
     * {@code X.gz} 를 중복본으로 보고 <b>지우므로</b> 어느 쪽이 먼저든 쓰이는 이름으로 본다.
     */
    public static Predicate<String> inHeapDir(File dir) {
        return n -> new File(dir, n).exists() || new File(dir, n + ".gz").exists()
                || (n.toLowerCase(Locale.ROOT).endsWith(".gz") && n.length() > 3
                    && new File(dir, n.substring(0, n.length() - 3)).exists());
    }
}
