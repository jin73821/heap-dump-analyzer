package com.heapdump.analyzer.service.promptsecurity;

import com.heapdump.analyzer.model.entity.LlmGuardLog;

import java.util.Collections;
import java.util.List;

/**
 * Prompt Security(PS) 검사 1회의 결과 (2026-12-21, 가이드 v1.7).
 *
 * <p>PS 가 돌려준 {@code action}(log / modify / block) 또는 호출 오류를 담는다. 앱이 그 결과를 <b>어떻게 적용할지</b>는
 * 앱 쪽 모드(PROTECT / DETECT)와 장애 정책(fail-open)이 정한다 — {@link #outcome}.
 *
 * <p>⚠ {@code violating_findings}(실제 개인정보 값이 들어 있다)는 담지 않는다. 기록·로그에는 정책 이름(violations)과
 * 추적 ID 만 남긴다.
 */
public final class PsVerdict {

    /** PS 가 돌려준 조치. ERROR 는 호출·응답 해석 실패. */
    public enum Kind { LOG, MODIFY, BLOCK, ERROR }

    /** 검사 대상 — 요청 본문 필드와 응답 섹션 이름이 여기서 갈린다. */
    public enum Target {
        PROMPT("prompt", "프롬프트"), RESPONSE("response", "응답"), FILE("file", "첨부 파일");
        public final String field;
        public final String label;
        Target(String field, String label) { this.field = field; this.label = label; }
    }

    /** 앱이 실제로 할 일. */
    public enum Outcome { PASS, PASS_MODIFIED, DENY }

    public final Kind kind;
    /** modify 일 때 LLM·사용자에게 대신 보낼 텍스트. */
    public final String modifiedText;
    /** PS 정책이 Detect(탐지 전용)로 처리했는지 — 참고 필드. */
    public final boolean monitorOnly;
    public final List<String> violations;
    public final String promptResponseId;
    /** PS 처리 시간(ms, totalLatency). 모르면 -1. */
    public final long latencyMs;
    /** HTTP 상태(호출 자체가 실패하면 0). */
    public final int httpStatus;
    /** ERROR 일 때 앱 내부 코드(PS_TIMEOUT·PS_CONNECT·PS_AUTH·PS_RATE_LIMIT·PS_SERVER·PS_BAD_REQUEST·PS_BAD_RESPONSE·PS_FILE_TIMEOUT·PS_IO). */
    public final String errorCode;
    /** ERROR 일 때 사유 — PS 의 {@code reason} 또는 예외 요약. 개인정보가 들어가지 않는 값만. */
    public final String reason;

    PsVerdict(Kind kind, String modifiedText, boolean monitorOnly, List<String> violations,
              String promptResponseId, long latencyMs, int httpStatus, String errorCode, String reason) {
        this.kind = kind;
        this.modifiedText = modifiedText;
        this.monitorOnly = monitorOnly;
        this.violations = violations == null ? Collections.emptyList() : Collections.unmodifiableList(violations);
        this.promptResponseId = promptResponseId;
        this.latencyMs = latencyMs;
        this.httpStatus = httpStatus;
        this.errorCode = errorCode;
        this.reason = reason;
    }

    public static PsVerdict error(String code, int httpStatus, String reason) {
        return new PsVerdict(Kind.ERROR, null, false, null, null, -1, httpStatus, code, reason);
    }

    public boolean isError() { return kind == Kind.ERROR; }

    /**
     * 앱이 할 일. PROTECT 는 PS 의 조치를 그대로 따르고, DETECT 는 언제나 원문을 통과시킨다(기록만).
     * 오류는 PROTECT 에서만 장애 정책을 따른다 — DETECT 는 애초에 막지 않는 모드라 오류에도 막지 않는다.
     */
    public Outcome outcome(PsMode mode, boolean failOpen) {
        boolean protect = mode == PsMode.PROTECT;
        switch (kind) {
            case MODIFY: return protect ? Outcome.PASS_MODIFIED : Outcome.PASS;
            case BLOCK:  return protect ? Outcome.DENY : Outcome.PASS;
            case ERROR:  return (protect && !failOpen) ? Outcome.DENY : Outcome.PASS;
            default:     return Outcome.PASS;
        }
    }

    /**
     * 탐지 이력({@code llm_guard_log.action})에 남길 값. 남길 것이 없으면 null —
     * log 이면서 위반 정책도 없으면 정상 통과라 기록하지 않는다.
     */
    public String logAction(PsMode mode) {
        boolean protect = mode == PsMode.PROTECT;
        switch (kind) {
            case MODIFY: return protect ? LlmGuardLog.ACT_PS_MODIFIED : LlmGuardLog.ACT_PS_DETECTED;
            case BLOCK:  return protect ? LlmGuardLog.ACT_PS_BLOCKED : LlmGuardLog.ACT_PS_DETECTED;
            case ERROR:  return LlmGuardLog.ACT_PS_ERROR;
            default:     return violations.isEmpty() ? null : LlmGuardLog.ACT_PS_DETECTED;
        }
    }

    /** 앱 로그용 짧은 결과 표기 — log|modify|block|error. */
    public String resultLabel() {
        return kind.name().toLowerCase(java.util.Locale.ROOT);
    }
}
