package com.heapdump.analyzer.service;

import com.heapdump.analyzer.model.SosReportResult;
import com.heapdump.analyzer.util.CommandLineSecrets;

import java.util.List;

/**
 * sosreport AI 프롬프트(2026-12-23). 원문이 아니라 <b>규칙이 만든 개요·소견만</b> 싣는다 — 본문은 {@link SosAliasMap} 으로
 * 호스트명·IP·MAC·계정을 별칭으로 바꾼 뒤에 보낸다. 파일명(호스트명이 들어 있다)은 넣지 않는다.
 * 명령줄·근거 줄의 비밀번호·토큰은 {@link CommandLineSecrets} 로 가린다(S8-001, 함정 147).
 * 길이 상한을 넘으면 본문만 자르고 형식 지시는 끝에 다시 붙인다(지시가 잘리면 JSON 이 아닌 답이 온다).
 */
public final class SosReportPromptBuilder {

    private SosReportPromptBuilder() {}

    static final int MAX_CHARS = 12_000;
    static final int MAX_FINDINGS = 20;

    static final String SYSTEM_PROMPT = "당신은 RHEL 계열 리눅스 장애 분석 전문가입니다. 주어진 sosreport 분석 결과(시스템 개요·파일시스템·"
            + "프로세스·규칙이 로그와 상태에서 찾은 소견)를 해석해 근본 원인과 조치를 제시하세요. "
            + "수치와 이름은 주어진 값만 인용하고 없는 값을 만들지 마세요. HOST_1·IP_1·USER_1 같은 이름은 가려 둔 별칭이니 그대로 쓰세요. "
            + "로그 소견은 수집 기간 전체에서 센 것이라 오래된 사건일 수 있습니다 — 처음·마지막 시각을 보고 판단하세요. "
            + "'수집 직전 재기동' 이 있으면 메모리·부하 수치는 장애 당시 값이 아닙니다. "
            + "recommendations 는 우선순위가 높은 3개까지, 각 항목에 확인할 명령이나 설정을 적으세요. "
            + "severity 는 Critical|High|Medium|Low 네 값 중 하나만 쓰세요. 반드시 마크다운 없이 순수 JSON 만 출력하세요.";

    private static final String FORMAT = "\n\n## 출력 형식\n아래 키를 가진 JSON 객체 하나만 출력하세요.\n"
            + "{\"severity\":\"Critical|High|Medium|Low\",\"summary\":\"한두 문장 요약\",\"rootCause\":\"근본 원인 추정과 근거\","
            + "\"recommendations\":[\"조치 1\",\"조치 2\",\"조치 3\"],\"checkCommands\":\"추가로 확인할 명령(줄바꿈으로 구분)\"}";

    public static String build(SosReportResult r, SosAliasMap alias) {
        StringBuilder sb = new StringBuilder(4096);
        SosReportResult.Overview o = r.getOverview();
        sb.append("# sosreport 분석 결과\n\n## 시스템 개요\n");
        line(sb, "호스트", o.getHostname());
        line(sb, "OS", o.getOsRelease());
        line(sb, "커널", o.getKernel());
        line(sb, "가상화", o.getVirtualization());
        line(sb, "수집 시각", o.getCollectedAt());
        line(sb, "가동 시간", o.getUptime());
        line(sb, "CPU", o.getCpuCount() == null ? null : o.getCpuCount() + "개" + (o.getCpuModel() == null ? "" : " (" + o.getCpuModel() + ")"));
        if (o.getMemTotalKb() != null) {
            line(sb, "메모리", "전체 " + mb(o.getMemTotalKb()) + ", 가용 " + mb(o.getMemAvailableKb())
                    + ", 스왑 " + mb(o.getSwapTotalKb()) + " 중 남은 " + mb(o.getSwapFreeKb()));
        }
        line(sb, "THP", o.getThp());
        line(sb, "SELinux", o.getSelinux());
        line(sb, "시각 동기화", o.getTimeSync());
        line(sb, "커널 taint", o.getTainted());
        line(sb, "프로세스", o.getProcessCount() == null ? null : o.getProcessCount() + "개(좀비 " + o.getZombieCount() + ")");

        if (!r.getFilesystems().isEmpty()) {
            sb.append("\n## 파일시스템(사용률 높은 순, 최대 10)\n");
            r.getFilesystems().stream()
                    .sorted((a, b) -> Integer.compare(b.getUsePct() == null ? 0 : b.getUsePct(), a.getUsePct() == null ? 0 : a.getUsePct()))
                    .limit(10)
                    .forEach(f -> sb.append("- ").append(f.getMount()).append(" ").append(f.getUsePct()).append("% (")
                            .append(mb(f.getSizeKb())).append(f.getInodePct() == null ? "" : ", inode " + f.getInodePct() + "%").append(")\n"));
        }
        if (!r.getTopProcs().isEmpty()) {
            sb.append("\n## 메모리 상위 프로세스\n");
            r.getTopProcs().stream().limit(8).forEach(p -> sb.append("- ").append(p.getUser()).append(" RSS ").append(mb(p.getRssKb()))
                    .append(" CPU ").append(p.getCpu()).append("% — ").append(cut(CommandLineSecrets.mask(p.getCommand()), 120)).append('\n'));
        }
        if (!r.getFailedUnits().isEmpty()) {
            sb.append("\n## 실패한 systemd 유닛\n").append(String.join(", ", r.getFailedUnits())).append('\n');
        }
        if (r.getVerdict() != null) {
            sb.append("\n## 종합 진단(규칙이 이은 것)\n").append(CommandLineSecrets.mask(r.getVerdict().getHeadline())).append('\n');
        }
        sb.append("\n## 소견 (").append(r.getFindings().size()).append("건, 심각도 순)\n");
        int n = 0;
        for (SosReportResult.Finding f : r.getFindings()) {
            if (n++ >= MAX_FINDINGS) { sb.append("- … 외 ").append(r.getFindings().size() - MAX_FINDINGS).append("건\n"); break; }
            sb.append("\n### [").append(f.getSeverity()).append("] ").append(f.getTitle()).append(" (").append(f.getCode()).append(")\n");
            sb.append(CommandLineSecrets.mask(f.getDetail())).append('\n');
            List<String> basis = f.getBasis();
            if (basis != null) {
                int k = 0;
                for (String b : basis) {
                    if (k++ >= 4) break;
                    sb.append("  근거: ").append(cut(CommandLineSecrets.mask(b), 240)).append('\n');
                }
            }
            if (f.getRelated() != null && !f.getRelated().isEmpty()) sb.append("  연관 소견: ").append(String.join(", ", f.getRelated())).append('\n');
        }
        String body = alias == null ? sb.toString() : alias.mask(sb.toString());
        int room = MAX_CHARS - FORMAT.length();
        if (body.length() > room) body = body.substring(0, room - 20) + "\n…(이하 생략)";
        return body + FORMAT;
    }

    private static void line(StringBuilder sb, String k, String v) {
        if (v == null || v.isBlank()) return;
        sb.append("- ").append(k).append(": ").append(cut(v, 300)).append('\n');
    }

    private static String mb(Long kb) { return kb == null ? "?" : mb(kb.longValue()); }

    private static String mb(long kb) {
        return kb >= 1024 * 1024 ? String.format("%.1f GiB", kb / (1024.0 * 1024)) : (kb / 1024) + " MiB";
    }

    private static String cut(String s, int max) { return s == null || s.length() <= max ? s : s.substring(0, max) + "…"; }
}
