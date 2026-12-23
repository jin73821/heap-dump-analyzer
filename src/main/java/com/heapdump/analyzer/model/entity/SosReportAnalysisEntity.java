package com.heapdump.analyzer.model.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * sosreport 파일 하나의 등록·분석 요약(2026-12-23). 상세 결과(JSON)와 엔트리 색인은 {@link SosReportResultDetailEntity} 에 둔다.
 *
 * <p>⚠ 요약 컬럼(호스트명 ~ 분석 시각)을 추가하면 {@code SosReportAnalyzerService.clearSummary} 에도 넣을 것 —
 * 같은 이름으로 다른 파일이 들어왔을 때 옛 결과의 흔적이 남는다.
 */
@Entity
@Table(name = "sosreport_analysis")
@Getter
@Setter
public class SosReportAnalysisEntity {

    public static final String STATUS_NOT_ANALYZED = "NOT_ANALYZED";
    public static final String STATUS_ANALYZING = "ANALYZING";
    public static final String STATUS_SUCCESS = "SUCCESS";
    public static final String STATUS_ERROR = "ERROR";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 500)
    private String filename;

    @Column(nullable = false, length = 20)
    private String status = STATUS_NOT_ANALYZED;

    /** 실패 코드(NOT_SOSREPORT·EXTRACT_LIMIT·NO_SPACE·TIMEOUT·CANCELLED·INTERRUPTED …). 성공이면 null. */
    @Column(name = "error_code", length = 40)
    private String errorCode;

    @Column(name = "error_message", columnDefinition = "TEXT")
    private String errorMessage;

    @Column(name = "file_size")
    private Long fileSize;

    @Column(name = "file_deleted", nullable = false)
    private boolean fileDeleted;

    @Column(name = "uploaded_by", length = 100)
    private String uploadedBy;

    /** 원격에서 가져왔으면 그 대상 서버 이름. */
    @Column(name = "source_server", length = 100)
    private String sourceServer;

    // ── 분석 요약 ───────────────────────────────────────────────

    @Column(length = 255)
    private String hostname;

    @Column(name = "os_release", length = 200)
    private String osRelease;

    @Column(length = 200)
    private String kernel;

    /** sosreport 를 만든 시각(수집 대상 서버 기준). */
    @Column(name = "collected_at")
    private LocalDateTime collectedAt;

    @Column(length = 20)
    private String severity;

    @Column(name = "finding_count")
    private Integer findingCount;

    @Column(name = "entry_count")
    private Integer entryCount;

    @Column(name = "extracted_bytes")
    private Long extractedBytes;

    @Column(length = 20)
    private String ruleset;

    @Column(name = "analysis_time_ms")
    private Long analysisTimeMs;

    @Column(name = "analyzed_at")
    private LocalDateTime analyzedAt;

    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @PrePersist
    public void onCreate() {
        LocalDateTime now = LocalDateTime.now();
        if (createdAt == null) createdAt = now;
        updatedAt = now;
    }

    @PreUpdate
    public void onUpdate() { updatedAt = LocalDateTime.now(); }

    /** 화면 표시용 크기 문자열(영속 필드 아님). */
    public String getFormattedSize() {
        return fileSize == null ? "-" : com.heapdump.analyzer.util.FormatUtils.formatBytes(fileSize);
    }
}
