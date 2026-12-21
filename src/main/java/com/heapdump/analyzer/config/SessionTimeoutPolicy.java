package com.heapdump.analyzer.config;

import java.util.List;
import java.util.Map;

/**
 * 세션 무동작 만료 시간의 허용값·변환 (2026-12-19, 보안 조치 S2-006).
 *
 * <p>종전에는 1~6시간을 <b>시간 단위</b>로만 고를 수 있어 점검 기준(보통 30분 이하)에 맞출 수 없었다. 이제 분 단위로 고르고
 * 상한 6시간은 그대로 둔다(사용자 결정, 12-19). 기본값은 30분이다. 운영값은 관리자가 계정 관리 화면이 아니라
 * Settings → Session timeout 에서 정한다.
 *
 * <p>settings.json 은 {@code sessionTimeoutMinutes} 로 저장한다. 옛 키 {@code sessionTimeoutHours}(1~6)만 있으면
 * 시간 × 60 으로 이어받는다 — 운영의 3시간 설정이 그대로 180분이 된다.
 */
public final class SessionTimeoutPolicy {

    /** 화면에서 고를 수 있는 값(분). 서버도 이 값만 받는다 — 화면 선택지와 저장값이 어긋나지 않게. */
    public static final List<Integer> ALLOWED_MINUTES = List.of(10, 20, 30, 60, 120, 180, 240, 300, 360);

    public static final int DEFAULT_MINUTES = 30;

    public static final String SETTINGS_KEY = "sessionTimeoutMinutes";
    /** 2.7.16 까지의 settings.json 키(시간 단위) — 읽기만 한다. */
    public static final String LEGACY_HOURS_KEY = "sessionTimeoutHours";

    private SessionTimeoutPolicy() {}

    public static boolean isAllowed(int minutes) {
        return ALLOWED_MINUTES.contains(minutes);
    }

    /** 허용값이 아니면 {@link IllegalArgumentException}(설정 API 가 400 으로 돌려준다). */
    public static int validate(int minutes) {
        if (!isAllowed(minutes)) {
            throw new IllegalArgumentException("세션 타임아웃은 10·20·30분 또는 1~6시간(시간 단위) 중에서 고를 수 있습니다.");
        }
        return minutes;
    }

    /**
     * settings.json 에서 복원할 값. 새 키가 유효하면 그것, 없거나 틀리면 옛 시간 키(1~6)를 분으로 바꾼다.
     *
     * @return 복원할 분, 둘 다 없거나 틀리면 {@code null}(지금 값을 유지)
     */
    public static Integer restoreMinutes(Map<String, Object> saved) {
        if (saved == null) return null;
        Object m = saved.get(SETTINGS_KEY);
        if (m instanceof Number n && n.doubleValue() == n.intValue() && isAllowed(n.intValue())) {
            return n.intValue();
        }
        Object h = saved.get(LEGACY_HOURS_KEY);
        if (h instanceof Number n && n.doubleValue() == n.intValue() && n.intValue() >= 1 && n.intValue() <= 6) {
            return n.intValue() * 60;
        }
        return null;
    }

    /** {@code server.servlet.session.timeout} 값 — Spring {@code Duration} 표기(예: {@code 30m}). */
    public static String toPropertyValue(int minutes) {
        return minutes + "m";
    }

    /** 사람이 읽는 표기 — 60분 이상은 시간으로. */
    public static String label(int minutes) {
        if (minutes >= 60 && minutes % 60 == 0) return (minutes / 60) + "시간";
        return minutes + "분";
    }
}
