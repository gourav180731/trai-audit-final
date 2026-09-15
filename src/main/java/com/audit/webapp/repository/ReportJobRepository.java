package com.audit.webapp.repository;

import com.audit.webapp.entity.ReportJob;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ReportJobRepository extends JpaRepository<ReportJob, Long> {
    List<ReportJob> findByBatchIdOrderByCreatedAtDesc(Long batchId);
    List<ReportJob> findTop10ByOrderByCreatedAtDesc();
    List<ReportJob> findByStatus(ReportJob.ReportStatus status);
}
