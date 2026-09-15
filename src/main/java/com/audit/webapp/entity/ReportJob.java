package com.audit.webapp.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

@Entity
@Table(name = "report_jobs", indexes = {
    @Index(name = "idx_rj_status", columnList = "status"),
    @Index(name = "idx_rj_batch", columnList = "batchId")
})
@Data @NoArgsConstructor @AllArgsConstructor @Builder
public class ReportJob {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long batchId;

    private LocalDateTime dateFrom;
    private LocalDateTime dateTo;

    @Column(length = 200)
    private String tspFilter;

    @Column(length = 20, nullable = false)
    @Enumerated(EnumType.STRING)
    @Builder.Default
    private ReportStatus status = ReportStatus.QUEUED;

    @Builder.Default
    private Integer progressPct = 0;

    private String generatedBy;

    private LocalDateTime createdAt;
    private LocalDateTime startedAt;
    private LocalDateTime completedAt;

    @Column(length = 500)
    private String fileName;

    private Long fileSizeBytes;

    @Column(length = 500)
    private String filePath;

    @Column(columnDefinition = "TEXT")
    private String errorMessage;

    private Long totalRecords;

    @PrePersist
    void prePersist() {
        if (createdAt == null) createdAt = LocalDateTime.now();
    }

    public enum ReportStatus {
        QUEUED, PROCESSING, COMPLETED, FAILED
    }
}
