package com.heapdump.analyzer.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * sosreport 분석 결과(2026-12-23) — {@code sosreport_result_detail.result_json} 에 통째로 저장되고 결과 화면·LLM 프롬프트가 읽는다.
 *
 * <p>⚠ 나중에 블록을 추가할 때는 {@code = new X()} 로 초기화하지 말 것 — 옛 JSON 에는 그 키가 없어 "문제 0건" 으로 보인다(함정 58 규약).
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class SosReportResult {

    public static final int SCHEMA = 1;

    private int schema = SCHEMA;
    private Meta meta = new Meta();
    private Overview overview = new Overview();
    private List<Filesystem> filesystems = new ArrayList<>();
    private List<Nic> nics = new ArrayList<>();
    private List<Proc> topProcs = new ArrayList<>();
    private List<String> failedUnits = new ArrayList<>();
    private List<LogStat> logStats = new ArrayList<>();
    private Kpi kpi = new Kpi();
    private List<Finding> findings = new ArrayList<>();
    private Diagnostics diagnostics = new Diagnostics();
    /** 종합 진단 — 이어지는 소견이 없으면 null. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Verdict verdict;
    /** xsos(외부 도구) 출력 — 도구가 없거나 꺼져 있으면 null. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Xsos xsos;

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Meta {
        /** 규칙 묶음 판 — 옛 결과를 가려 재분석을 안내한다. */
        private String ruleset;
        private String sosVersion;
        /** 아카이브 최상위 디렉토리 이름. */
        private String root;
        private int entries;
        private long extractedBytes;
        private long analysisMs;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Overview {
        private String hostname;
        private String fqdn;
        private String osRelease;
        private String kernel;
        private String arch;
        private String virtualization;
        private String hardware;
        /** {@code uptime} 한 줄 그대로. */
        private String uptime;
        /** 가동 시간(분). 알 수 없으면 null. */
        private Long uptimeMinutes;
        /** 수집 시각({@code date} 출력 그대로). */
        private String collectedAt;
        private String timezone;
        private Integer cpuCount;
        private String cpuModel;
        private Double load1, load5, load15;
        private Long memTotalKb, memAvailableKb, memFreeKb, cachedKb, swapTotalKb, swapFreeKb;
        private Long hugePagesTotal, hugePagesFree;
        private String thp;
        private String selinux;
        private Integer packageCount;
        private List<String> kernelPackages;
        private String cmdline;
        private Integer processCount;
        private Integer zombieCount;
        private String tainted;
        private String timeSync;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Filesystem {
        private String device;
        private String type;
        private String mount;
        private long sizeKb, usedKb, availKb;
        private Integer usePct;
        private Integer inodePct;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Nic {
        private String name;
        private String state;
        private List<String> addrs = new ArrayList<>();
        private long rxErrors, rxDropped, txErrors, txDropped;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Proc {
        private String user;
        private String pid;
        private double cpu, mem;
        private long rssKb;
        private String command;
    }

    /** 로그에서 센 시그니처 하나. */
    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class LogStat {
        private String code;
        /** 어느 로그에서 셌는가 — messages / dmesg / journal / audit */
        private String source;
        private int count;
        private String first, last;
        private List<String> samples = new ArrayList<>();
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Kpi {
        private String severity = "Info";
        private int findingCount;
        private int critical, high, medium, low, info;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Finding {
        private String code;
        private String severity;         // Critical / High / Medium / Low / Info
        private String area;             // 커널 / 메모리 / 저장장치 / 부하 / 서비스 / 네트워크 / 설정 / 수집
        private String title;
        private String detail;
        private String advice;
        private Map<String, Object> evidence = new LinkedHashMap<>();
        /** 근거 줄 — 원문 로그 줄이나 수치 문장(최대 8). */
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private List<String> basis;
        /** 근거를 읽은 파일(색인 경로) — 화면이 '원문' 탭으로 건너간다. */
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private String source;
        /** 원인·결과로 이어진 소견 코드. */
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private List<String> related;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Verdict {
        private String headline;
        private List<String> points = new ArrayList<>();
        private List<String> codes = new ArrayList<>();
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Diagnostics {
        private int files, dirs, links;
        private int skippedInvalid, skippedSpecial, skippedLinks, skippedLarge;
        private List<String> largeNames = new ArrayList<>();
        /** 읽으려 했지만 없던 자료(개요 항목이 비는 이유). */
        private List<String> missing = new ArrayList<>();
        private List<String> ruleFailures = new ArrayList<>();
        private long logBytes;
        private int logFiles;
        private boolean logTruncated;
        private boolean indexTruncated;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Xsos {
        /** OK / MISSING / FAILED / TIMEOUT */
        private String status;
        private String message;
        private String text;
        private Boolean truncated;
        private Long elapsedMs;
    }
}
