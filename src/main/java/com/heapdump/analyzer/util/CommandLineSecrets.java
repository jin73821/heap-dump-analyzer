package com.heapdump.analyzer.util;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 명령줄·로그 한 줄에서 비밀값을 {@code ****} 로 바꾼다 — LLM 프롬프트에 싣기 전용(2026-12-24, 보안 조치 S8-001).
 *
 * <p>분석 프롬프트는 입력 점검(LLM Guard)을 거치지 않는다(함정 88). 그래서 프로세스 명령줄·gdb 인자를 싣는 프롬프트
 * 조립기가 직접 거른다. 화면·PDF 에 보이는 값은 바꾸지 않는다.
 *
 * <p>{@code ps} 출력은 따옴표를 잃으므로 값은 다음 공백까지로 본다. 모호하면 <b>가리는 쪽</b>이다 —
 * 옵션 값 하나를 덜 보여 주는 손해가 비밀번호가 나가는 손해보다 작다.
 * ⚠ 자르기({@code cut}) <b>전에</b> 부를 것 — 먼저 자르면 {@code user:pass@host} 처럼 뒤를 보고 판단하는 모양을 놓친다.
 * ⚠ 이름으로 비밀인지 알 수 없는 값(위치 인자, {@code s=0x… "값"})은 찾지 못한다.
 */
public final class CommandLineSecrets {

    public static final String MASK = "****";

    private CommandLineSecrets() {}

    /** 이보다 긴 줄은 앞부분만 본다 — 프롬프트는 어차피 수백 자에서 자른다. */
    static final int MAX_SCAN = 8_000;

    private static final String KEY = "(?:passphrase|passw(?:or)?d|passwrd|pwd|secret|token|credential"
            + "|(?:api|access|secret|private|encrypt(?:ion)?|license|shared|auth|master|signing)[_.-]?key)";
    /** {@code =}·옵션 형태에서만 쓰는 넓은 이름({@code --db-pass=}). 콜론 형태에 쓰면 'Pass 1: …' 같은 로그가 걸린다. */
    private static final String KEY_WIDE = "(?:" + KEY + "|pass)";
    private static final String TAIL = "[\\w.\\-]{0,64}";
    /** gdb 의 {@code 0x7ffe… "문자열"} · 따옴표 값(닫는 따옴표가 잘려도) · 다음 공백까지. */
    private static final String VALUE = "(?:0x[0-9a-fA-F]{1,16}[ \\t]+\"(?:[^\"\\\\]|\\\\.)*+\"?"
            + "|\"(?:[^\"\\\\]|\\\\.)*+\"?|'[^']*+'?|\\S+)";

    private record Rule(Pattern pattern, String replacement) {}

    private static Rule rule(String regex, String replacement) {
        return new Rule(Pattern.compile(regex), replacement);
    }

    private static final Rule[] RULES = {
            // scheme://user:pass@host — 값에 '@' 가 있어도 마지막 '@' 까지
            rule("(://[^\\s/:@]{0,128}:)[^\\s/]+(?=@)", "$1" + MASK),
            // 파서가 줄을 먼저 잘라 '@' 가 없어진 경우(sosreport 명령줄은 200자에서 잘려 저장된다) — 숫자뿐이면 포트다
            rule("(://[^\\s/:@]{1,128}:)(?![0-9]{1,5}…?$)[^\\s/]+$", "$1" + MASK),
            // sqlplus user/pass@db · jdbc:oracle:thin:user/pass@host (경로 /a/b@c 는 '/' 로 시작해 걸리지 않는다)
            rule("((?<![^\\s:\"'])[\\w.$#\\-]{1,64}/)[^\\s/@]+(?=@)", "$1" + MASK),
            rule("(?i)(\\bauthorization[\"']?[ \\t]*[:=][ \\t]*[\"']?(?:(?:bearer|basic|digest|negotiate)[ \\t]+)?)[^\\s\"']+", "$1" + MASK),
            rule("(?i)(\\bbearer[ \\t]+)[A-Za-z0-9._~+/=\\-]{8,}", "$1" + MASK),
            // -Ddb.password=값 · DB_PASS=값 · password = 값 (띄어 쓴 값이 '-' 로 시작하면 다음 옵션으로 본다)
            rule("(?i)(" + KEY_WIDE + TAIL + "[\"']?=)" + VALUE, "$1" + MASK),
            rule("(?i)(" + KEY_WIDE + TAIL + "[\"']?[ \\t]*=[ \\t]+)(?!-)" + VALUE, "$1" + MASK),
            rule("(?i)(" + KEY_WIDE + TAIL + "[\"']?[ \\t]+=)" + VALUE, "$1" + MASK),
            // password: 값 · "password":"값"
            rule("(?i)(" + KEY + "[\"']?[ \\t]*:[ \\t]*)" + VALUE, "$1" + MASK),
            // --password 값 · -storepass 값 · -passin pass:값
            rule("(?i)((?<![^\\s\"'])--?[\\w.\\-]{0,64}?" + KEY_WIDE + TAIL + "[ \\t]+)(?!-)" + VALUE, "$1" + MASK),
            // curl -u user:pass
            rule("((?<!\\S)(?:-u|--user|--proxy-user)[ \\t=]*[^\\s:]{1,128}:)\\S+", "$1" + MASK),
            // 이름 없이도 알아볼 수 있는 키
            rule("\\b(?:sk-[A-Za-z0-9_\\-]{16,}|AKIA[0-9A-Z]{16}|gh[pousr]_[A-Za-z0-9]{20,}|xox[abprs]-[A-Za-z0-9\\-]{10,}"
                    + "|eyJ[A-Za-z0-9_\\-]{10,}\\.[A-Za-z0-9_\\-]{5,}(?:\\.[A-Za-z0-9_\\-]*)?)", MASK),
    };

    /** 짧은 옵션은 프로그램마다 뜻이 달라({@code ssh -p 22}·{@code mkdir -p}) 해당 프로그램이 있을 때만 본다. */
    private static final String AT_PROGRAM = "(?:^|[\\s/;|&(\"'`=])";
    private static final Pattern MYSQL = Pattern.compile(AT_PROGRAM + "(?:mysql|mariadb|mariabackup|xtrabackup|innobackupex|7z)\\w*(?:-\\w+)*\\s");
    private static final Pattern SEPARATE_P = Pattern.compile(AT_PROGRAM + "(?:sshpass|mongo\\w*)\\s");
    private static final Pattern UPPER_P = Pattern.compile(AT_PROGRAM + "(?:sqlcmd|bcp|isql)\\s");
    private static final Pattern REDIS = Pattern.compile(AT_PROGRAM + "redis-cli\\s");
    private static final Pattern LDAP = Pattern.compile(AT_PROGRAM + "ldap\\w+\\s");

    private static final Pattern OPT_P_ATTACHED = Pattern.compile("((?<!\\S)-p)\\S+");
    private static final Pattern OPT_P = Pattern.compile("((?<!\\S)-p[ \\t]*)[^\\s\\-]\\S*");
    private static final Pattern OPT_UPPER_P = Pattern.compile("((?<!\\S)-P[ \\t]*)[^\\s\\-]\\S*");
    private static final Pattern OPT_A = Pattern.compile("((?<!\\S)-a[ \\t]+)\\S+");
    private static final Pattern OPT_W = Pattern.compile("((?<!\\S)-w[ \\t]*)[^\\s\\-]\\S*");

    /** 비밀값을 가린 문자열. null·빈 문자열은 그대로. */
    public static String mask(String line) {
        if (line == null || line.isEmpty()) return line;
        String s = line.length() > MAX_SCAN ? line.substring(0, MAX_SCAN) : line;
        s = option(s, MYSQL, OPT_P_ATTACHED);
        s = option(s, SEPARATE_P, OPT_P);
        s = option(s, UPPER_P, OPT_UPPER_P);
        s = option(s, REDIS, OPT_A);
        s = option(s, LDAP, OPT_W);
        for (Rule r : RULES) s = r.pattern().matcher(s).replaceAll(r.replacement());
        return s;
    }

    private static String option(String s, Pattern program, Pattern option) {
        Matcher m = program.matcher(s);
        if (!m.find()) return s;
        int from = m.end() - 1;   // 프로그램 이름 뒤의 옵션만 — 앞의 'mkdir -p dir && mysql …' 는 그대로
        return s.substring(0, from) + option.matcher(s.substring(from)).replaceAll("$1" + MASK);
    }
}
