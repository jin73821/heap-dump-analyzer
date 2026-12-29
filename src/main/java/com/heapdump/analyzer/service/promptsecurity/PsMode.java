package com.heapdump.analyzer.service.promptsecurity;

/**
 * 앱 쪽 Prompt Security 적용 모드 (2026-12-21).
 * {@code application.properties} 의 {@code prompt-security.mode} 로만 정하고 기동할 때 읽는다(2026-12-29) — 화면은 표시만 한다.
 *
 * <ul>
 *   <li>{@link #PROTECT} — PS 의 action(log / modify / block)을 그대로 적용한다. 스트리밍 응답은 끝까지 모았다가
 *       검사한 뒤 내보낸다(조각을 먼저 보내면 차단·가림이 의미 없다).</li>
 *   <li>{@link #DETECT} — 검사·기록만 하고 언제나 원문을 전달한다. 검사는 비동기라 지연이 붙지 않는다.</li>
 * </ul>
 *
 * <p>PS 서버 정책의 Detect({@code monitor_only=true})와는 별개다 — 그 경우 PS 는 언제나 log 를 돌려주므로
 * 앱이 PROTECT 여도 차단·가림이 일어나지 않는다(관리자 연결 시험이 경고한다).
 */
public enum PsMode {
    PROTECT, DETECT;

    /** 모르는 값은 DETECT(막지 않는 쪽 — 설정 오타 하나로 AI 기능이 멈추지 않게). */
    public static PsMode parse(String v) {
        if (v != null && "PROTECT".equalsIgnoreCase(v.trim())) return PROTECT;
        return DETECT;
    }

    /** 비었거나(기본값) 아는 값인가 — 오타를 기동 로그로 알리는 데 쓴다. */
    static boolean isKnown(String v) {
        if (v == null || v.trim().isEmpty()) return true;
        String t = v.trim();
        return "PROTECT".equalsIgnoreCase(t) || "DETECT".equalsIgnoreCase(t);
    }
}
