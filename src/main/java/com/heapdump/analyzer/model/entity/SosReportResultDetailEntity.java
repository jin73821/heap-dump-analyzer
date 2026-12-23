package com.heapdump.analyzer.model.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

/**
 * sosreport 분석 상세(2026-12-23) — 결과 JSON({@code SosReportResult})과 엔트리 색인 JSON.
 * 색인을 따로 둔 것은 결과 화면이 처음 열릴 때 2만 줄짜리 색인까지 받지 않게 하려는 것이다('원문' 탭을 열 때만 받는다).
 * LONGTEXT 명시(함정 16).
 */
@Entity
@Table(name = "sosreport_result_detail")
public class SosReportResultDetailEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 500)
    private String filename;

    @Column(name = "result_json", columnDefinition = "LONGTEXT")
    private String resultJson;

    /** {@code {"root":…, "truncated":bool, "entries":[[path,size,type,link?],…]}} */
    @Column(name = "entry_index_json", columnDefinition = "LONGTEXT")
    private String entryIndexJson;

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

    public Long getId() { return id; }
    public String getFilename() { return filename; }
    public void setFilename(String filename) { this.filename = filename; }
    public String getResultJson() { return resultJson; }
    public void setResultJson(String resultJson) { this.resultJson = resultJson; }
    public String getEntryIndexJson() { return entryIndexJson; }
    public void setEntryIndexJson(String entryIndexJson) { this.entryIndexJson = entryIndexJson; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
}
