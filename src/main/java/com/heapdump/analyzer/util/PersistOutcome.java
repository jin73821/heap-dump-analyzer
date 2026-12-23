package com.heapdump.analyzer.util;

import java.util.Map;

/**
 * 설정 저장 결과를 응답에 싣는다 (보안 조치 S6-003, 2026-12-23).
 *
 * <p>설정 setter 는 메모리에 먼저 적용하고 settings.json 에 쓴다. 쓰기만 실패하면 지금은 동작하지만 재기동하면 이전 값으로 돌아간다.
 * 종전에는 이 경우에도 {@code success:true} 만 돌려줘 관리자가 2차 인증·계정 잠금이 저장된 줄 알았다.
 * 적용은 됐으므로 {@code success} 는 그대로 두고 {@code persisted:false} + {@code warning} 을 더한다 — 화면은 {@code Common.savedToast} 가 읽는다.
 */
public final class PersistOutcome {

    public static final String WARNING =
            "변경은 지금 적용됐지만 설정 파일에 저장하지 못했습니다. 재기동하면 이전 값으로 돌아갑니다. 디스크 여유 공간을 확인한 뒤 다시 저장하세요.";

    private PersistOutcome() { }

    public static void put(Map<String, Object> resp, boolean persisted) {
        resp.put("persisted", persisted);
        if (!persisted) resp.put("warning", WARNING);
    }
}
