package com.heapdump.analyzer.repository;

import com.heapdump.analyzer.model.entity.SosReportAnalysisEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface SosReportAnalysisRepository extends JpaRepository<SosReportAnalysisEntity, Long> {
    Optional<SosReportAnalysisEntity> findByFilename(String filename);
    List<SosReportAnalysisEntity> findAllByOrderByCreatedAtDesc();
    List<SosReportAnalysisEntity> findByStatus(String status);
}
