package com.audit.webapp.service;

import com.audit.webapp.config.AuditProperties;
import com.audit.webapp.entity.ReportJob;
import com.audit.webapp.repository.GeneratedReportRepository;
import com.audit.webapp.repository.ReportJobRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.Stream;

@Component
@RequiredArgsConstructor
@Slf4j
public class ReportRetentionService {

    private final AuditProperties props;
    private final ReportJobRepository jobRepo;
    private final GeneratedReportRepository reportRepo;

    // Daily at 03:00
    @Scheduled(cron = "0 0 3 * * *")
    @Transactional
    public void cleanUp() {
        int fileRetention = props.getReport().getRetentionDays();
        int jobRetention = props.getReport().getJobRetentionDays();
        cleanReportFiles(fileRetention);
        cleanReportJobs(jobRetention);
    }

    public void cleanReportFiles(int retentionDays) {
        if (retentionDays <= 0) return;
        File dir = new File("./data/reports");
        if (!dir.exists()) return;
        long cutoff = System.currentTimeMillis() - (long) retentionDays * 24 * 60 * 60 * 1000;
        File[] files = dir.listFiles();
        if (files == null) return;
        int deleted = 0, kept = 0, failed = 0;
        for (File f : files) {
            if (f.lastModified() < cutoff) {
                // Never delete if associated job is PROCESSING
                try {
                    String name = f.getName();
                    // format: {id}_{filename}
                    int us = name.indexOf('_');
                    if (us > 0) {
                        try {
                            Long id = Long.parseLong(name.substring(0, us));
                            // check if any report_job references this filePath and is PROCESSING
                            // For generated_reports, check not needed — they are COMPLETED only
                            // For report_jobs, check status
                            var job = jobRepo.findById(id).orElse(null);
                            if (job != null && job.getStatus() == ReportJob.ReportStatus.PROCESSING) {
                                kept++;
                                continue;
                            }
                        } catch (NumberFormatException ignored) {}
                    }
                    if (Files.deleteIfExists(f.toPath())) deleted++; else failed++;
                } catch (Exception e) {
                    log.debug("Retention delete failed for {}: {}", f.getName(), e.getMessage());
                    failed++;
                }
            } else {
                kept++;
            }
        }
        log.info("Report file retention: retentionDays={}, deleted={}, kept={}, failed={}, dir={}", retentionDays, deleted, kept, failed, dir.getAbsolutePath());
    }

    public void cleanReportJobs(int retentionDays) {
        if (retentionDays <= 0) return;
        LocalDateTime cutoff = LocalDateTime.now().minusDays(retentionDays);
        // Only purge COMPLETED/FAILED older than cutoff, never PROCESSING/QUEUED
        List<ReportJob> oldJobs = jobRepo.findAll().stream()
                .filter(j -> j.getCreatedAt() != null && j.getCreatedAt().isBefore(cutoff))
                .filter(j -> j.getStatus() == ReportJob.ReportStatus.COMPLETED || j.getStatus() == ReportJob.ReportStatus.FAILED)
                .toList();
        int purged = 0;
        for (ReportJob j : oldJobs) {
            try {
                // delete associated file if still exists (outside retention for files, but ensure)
                if (j.getFilePath() != null) {
                    try { Files.deleteIfExists(Path.of(j.getFilePath())); } catch (Exception ignored) {}
                }
                jobRepo.delete(j);
                purged++;
            } catch (Exception e) {
                log.warn("Failed to purge old job {}: {}", j.getId(), e.getMessage());
            }
        }
        if (purged > 0) log.info("Report job retention: retentionDays={}, purged {} old jobs (COMPLETED/FAILED)", retentionDays, purged);
        else log.debug("Report job retention check: no old jobs to purge (retentionDays={})", retentionDays);
    }
}
