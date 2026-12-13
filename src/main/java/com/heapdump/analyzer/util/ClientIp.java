package com.heapdump.analyzer.util;

import jakarta.servlet.http.HttpServletRequest;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 클라이언트 IP 판정 — 신뢰하는 프록시가 보낸 헤더만 믿는다 (보안 조치 S1-011, 2026-12-12).
 *
 * <p>종전 {@code LoginHistoryRecorder.extractIp}·{@code AccountRequestController.clientIp} 는 {@code X-Forwarded-For} 등을
 * 무조건 믿었다. 그래서 헤더 한 줄로 비인증 계정 신청의 IP 기준 요청 제한을 피하고, 로그인 이력·LLM Guard 이력의 IP 를
 * 마음대로 적을 수 있었다.
 *
 * <p>규칙:
 * <ul>
 *   <li><b>프록시 IP 사용이 꺼져 있으면(기본) 헤더를 보지 않는다</b> — 직접 연결한 주소({@code getRemoteAddr})가 답이다.
 *       켜고 끄는 것과 프록시 목록은 관리자 화면(계정 관리 → 설정 → Client IP)에서 바꾼다({@code ClientIpConfigService},
 *       2026-12-12 v2.7.13).</li>
 *   <li>켜져 있어도 직접 연결한 주소가 <b>등록한 프록시 IP</b>(쉼표로 구분한 IP 또는 CIDR)일 때만 헤더를 본다. 내부망 {@code /dump}
 *       프록시처럼 앞단 프록시 뒤에서 운영하면 그 주소를 넣어야 이력에 실제 사용자 IP 가 남는다. 넣지 않으면 모든 요청이 프록시 IP 로
 *       기록된다(안전한 쪽으로 틀린다). 모든 주소를 뜻하는 {@code /0} 은 받지 않는다 — 종전 취약 동작으로 돌아가는 설정이다.</li>
 *   <li>{@code X-Forwarded-For} 는 <b>오른쪽부터</b> 읽어 신뢰 프록시가 아닌 첫 주소를 쓴다. 왼쪽 값은 클라이언트가 보낸 그대로라
 *       믿을 수 없다. 모양이 IP 가 아닌 값을 만나면 거기서 멈추고 직접 연결 주소를 쓴다.</li>
 *   <li>값은 IP 리터럴만 통과시킨다(DNS 조회 없음). 그래서 반환값을 그대로 로그·DB 에 써도 줄바꿈 주입이 없다.</li>
 * </ul>
 */
public final class ClientIp {

    /** 신뢰 프록시가 XFF 를 쓰지 않을 때 보는 단일 값 헤더. */
    private static final String[] SINGLE_VALUE_HEADERS = {"X-Real-IP", "Proxy-Client-IP", "WL-Proxy-Client-IP"};

    private static final Pattern IPV4 = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");
    private static final Pattern IPV4_WITH_PORT = Pattern.compile("^(\\d{1,3}(\\.\\d{1,3}){3}):\\d{1,5}$");
    private static final Pattern IPV6 = Pattern.compile("^[0-9a-fA-F:.]{2,45}$");

    /** 사용 여부와 목록을 한 번에 바꾼다 — 요청 스레드가 둘이 어긋난 순간(켜짐 + 옛 목록)을 보지 않게. */
    private record State(boolean enabled, List<Cidr> trusted) {}

    private static volatile State state = new State(false, List.of());

    private ClientIp() {}

    /**
     * 프록시 IP 사용 여부와 프록시 목록을 바꾼다. 잘못된 항목은 건너뛰고 그 목록을 돌려준다(설정 경고용).
     * 켜져 있어도 유효한 항목이 하나도 없으면 아무 헤더도 믿지 않는다.
     */
    public static List<String> configure(boolean enabled, String spec) {
        List<String> invalid = new ArrayList<>();
        List<Cidr> parsed = parse(spec, invalid);
        state = new State(enabled, Collections.unmodifiableList(parsed));
        return invalid;
    }

    /** 적용하지 않고 잘못된 항목만 돌려준다(저장 전 검사용). */
    public static List<String> invalidEntries(String spec) {
        List<String> invalid = new ArrayList<>();
        parse(spec, invalid);
        return invalid;
    }

    /** 유효한 항목만 쉼표+공백으로 이은 문자열 — 저장값. 줄바꿈 등은 유효한 항목이 될 수 없어 저장값에 남지 않는다. */
    public static String normalize(String spec) {
        List<String> out = new ArrayList<>();
        for (Cidr c : parse(spec, new ArrayList<>())) out.add(c.toString());
        return String.join(", ", out);
    }

    /** 유효한 항목 수. */
    public static int countEntries(String spec) {
        return parse(spec, new ArrayList<>()).size();
    }

    public static boolean isProxyEnabled() {
        return state.enabled();
    }

    /** 현재 프록시 목록(로그용). */
    public static List<String> trustedProxies() {
        List<String> out = new ArrayList<>();
        for (Cidr c : state.trusted()) out.add(c.toString());
        return out;
    }

    public static String resolve(HttpServletRequest req) {
        String remote = req.getRemoteAddr();
        State st = state;
        if (!st.enabled() || !isTrusted(st, remote)) return remote;

        List<String> xff = headerValues(req, "X-Forwarded-For");
        if (!xff.isEmpty()) {
            String leftmostTrusted = null;
            for (int i = xff.size() - 1; i >= 0; i--) {
                String ip = literal(xff.get(i));
                if (ip == null) return remote;          // 모양이 깨진 사슬 — 그 왼쪽은 믿지 않는다
                if (!isTrusted(st, ip)) return ip;
                leftmostTrusted = ip;
            }
            return leftmostTrusted;                     // 사슬 전체가 신뢰 프록시 — 맨 왼쪽
        }
        for (String h : SINGLE_VALUE_HEADERS) {
            String ip = literal(req.getHeader(h));
            if (ip != null) return ip;
        }
        return remote;
    }

    /**
     * 이 요청을 브라우저가 https 로 보냈는가 — Secure 쿠키가 켜진 서버에 http 로 들어와 로그인이 막힌 경우를 로그로 알리는 데 쓴다(S2-006, 함정 105).
     * Tomcat 이 직접 TLS 를 받았거나, 프록시 IP 사용이 켜져 있고 <b>등록한 프록시</b>가 {@code X-Forwarded-Proto: https} 를 보냈을 때만 참이다.
     * 다른 주소가 보낸 헤더는 믿지 않는다({@link #resolve} 와 같은 기준).
     */
    public static boolean isHttps(HttpServletRequest req) {
        if (req.isSecure()) return true;
        State st = state;
        if (!st.enabled() || !isTrusted(st, req.getRemoteAddr())) return false;
        List<String> proto = headerValues(req, "X-Forwarded-Proto");
        // 프록시가 여러 단이면 쉼표로 이어진다 — 브라우저 쪽(맨 왼쪽) 값을 본다
        return !proto.isEmpty() && "https".equalsIgnoreCase(proto.get(0).trim());
    }

    /** 프록시 목록에 드는 주소인가 — 사용 여부와 무관하게 목록만 본다. */
    static boolean isTrusted(String ip) {
        return isTrusted(state, ip);
    }

    private static boolean isTrusted(State st, String ip) {
        InetAddress a = toAddress(ip);
        if (a == null) return false;
        for (Cidr c : st.trusted()) {
            if (c.contains(a)) return true;
        }
        return false;
    }

    /** 같은 이름의 헤더가 여러 줄이어도 합쳐서 쉼표 단위로 나눈다. */
    private static List<String> headerValues(HttpServletRequest req, String name) {
        List<String> out = new ArrayList<>();
        Enumeration<String> e = req.getHeaders(name);
        if (e == null) return out;
        while (e.hasMoreElements()) {
            String line = e.nextElement();
            if (line == null) continue;
            for (String part : line.split(",")) {
                if (!part.trim().isEmpty()) out.add(part);
            }
        }
        return out;
    }

    /** IP 리터럴이면 정규화한 문자열, 아니면 null. {@code [v6]}·IPv4 포트 표기는 벗긴다. */
    static String literal(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty() || "unknown".equalsIgnoreCase(s)) return null;
        java.util.regex.Matcher pm = IPV4_WITH_PORT.matcher(s);
        if (pm.matches()) s = pm.group(1);
        if (s.startsWith("[") && s.indexOf(']') > 0) s = s.substring(1, s.indexOf(']'));
        if (toAddress(s) == null) return null;
        return s;
    }

    /** IP 리터럴만 InetAddress 로 — 이름은 받지 않는다(그래야 DNS 조회가 일어나지 않는다). */
    private static InetAddress toAddress(String s) {
        if (s == null) return null;
        String v = s.trim();
        int zone = v.indexOf('%');
        if (zone > 0) v = v.substring(0, zone);
        boolean v4 = IPV4.matcher(v).matches();
        boolean v6 = !v4 && v.indexOf(':') >= 0 && IPV6.matcher(v).matches();
        if (!v4 && !v6) return null;
        if (v4) {
            for (String oct : v.split("\\.")) {
                if (Integer.parseInt(oct) > 255) return null;
            }
        }
        try {
            return InetAddress.getByName(v);
        } catch (UnknownHostException e) {
            return null;
        }
    }

    private static List<Cidr> parse(String spec, List<String> invalid) {
        List<Cidr> out = new ArrayList<>();
        if (spec == null) return out;
        for (String raw : spec.split(",")) {
            String s = raw.trim();
            if (s.isEmpty()) continue;
            Cidr c = Cidr.parse(s);
            if (c == null) invalid.add(s); else out.add(c);
        }
        return out;
    }

    /** IP 또는 CIDR 한 항목. */
    private static final class Cidr {
        private final byte[] network;
        private final int prefix;
        private final String text;

        private Cidr(byte[] network, int prefix, String text) {
            this.network = network;
            this.prefix = prefix;
            this.text = text;
        }

        static Cidr parse(String s) {
            if (s == null || s.isEmpty()) return null;
            String addr = s;
            int prefix = -1;
            int slash = s.indexOf('/');
            if (slash >= 0) {
                addr = s.substring(0, slash);
                try {
                    prefix = Integer.parseInt(s.substring(slash + 1).trim());
                } catch (NumberFormatException e) {
                    return null;
                }
            }
            InetAddress a = toAddress(addr);
            if (a == null) return null;
            byte[] b = a.getAddress();
            int max = b.length * 8;
            if (prefix < 0) prefix = max;
            if (prefix > max) return null;
            if (prefix == 0) return null;   // 0.0.0.0/0·::/0 = 모든 주소 — 누구나 헤더로 IP 를 지어내던 종전 동작이 된다
            return new Cidr(b, prefix, s);
        }

        boolean contains(InetAddress a) {
            byte[] b = a.getAddress();
            if (b.length != network.length) return false;
            int full = prefix / 8;
            for (int i = 0; i < full; i++) {
                if (b[i] != network[i]) return false;
            }
            int rest = prefix % 8;
            if (rest == 0) return true;
            int mask = (0xFF << (8 - rest)) & 0xFF;
            return (b[full] & mask) == (network[full] & mask);
        }

        @Override
        public String toString() {
            return text;
        }
    }
}
