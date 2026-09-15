package com.audit.webapp.service;

import com.audit.webapp.entity.ReportJob;
import com.audit.webapp.repository.ReportJobRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.File;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.util.concurrent.CompletableFuture;

@Service
@RequiredArgsConstructor
@Slf4j
public class ReportJobService {

    private final ReportJobRepository jobRepo;
    private final TspReportGenerationService tspReportGenerationService;
    private final ReportExportService exportService;
    private final com.audit.webapp.repository.DiscrepancyRecordRepository discrepancyRepo;

    @Transactional
    public ReportJob createJob(Long batchId, LocalDateTime from, LocalDateTime to, String tspFilter, String triggeredBy, String fileType) {
        ReportJob job = ReportJob.builder()
                .batchId(batchId)
                .dateFrom(from)
                .dateTo(to)
                .tspFilter(tspFilter)
                .status(ReportJob.ReportStatus.QUEUED)
                .progressPct(0)
                .generatedBy(triggeredBy)
                .createdAt(LocalDateTime.now())
                .fileName(fileType)
                .build();
        // Store fileType in fileName temporarily; actual fileName set on completion
        return jobRepo.save(job);
    }

    @Async
    public CompletableFuture<ReportJob> processJobAsync(Long jobId) {
        ReportJob job = jobRepo.findById(jobId).orElseThrow();
        try {
            job.setStatus(ReportJob.ReportStatus.PROCESSING);
            job.setStartedAt(LocalDateTime.now());
            job.setProgressPct(5);
            jobRepo.save(job);

            String fileType = job.getFileName(); // stored type hint
            File outFile;
            String finalFileName;

            if ("EXCEL".equalsIgnoreCase(fileType) || fileType.endsWith(".xlsx") || fileType.endsWith(".zip")) {
                // Use streaming generation to temp file
                boolean isAll = job.getTspFilter() == null || job.getTspFilter().isBlank() || job.getTspFilter().equalsIgnoreCase("ALL");
                if (isAll) {
                    finalFileName = "All_TSP_Discrepancies_" + job.getDateFrom().toLocalDate() + "_-_" + job.getDateTo().toLocalDate() + ".zip";
                    outFile = tspReportGenerationService.generateAllTspReportsToFile(job.getBatchId(), job.getDateFrom(), job.getDateTo(), job.getProgressPct() != null ? p -> updateProgress(jobId, p) : null);
                    // generateAllTspReportsToFile returns ZIP file
                } else {
                    finalFileName = tspReportGenerationService.generateFilename(job.getTspFilter(), job.getDateFrom(), job.getDateTo());
                    outFile = tspReportGenerationService.generateSingleTspReportToFile(job.getBatchId(), job.getTspFilter(), job.getDateFrom(), job.getDateTo());
                }
                job.setFileName(finalFileName);
                job.setFilePath(outFile.getAbsolutePath());
                job.setFileSizeBytes(outFile.length());
            } else if ("CSV".equalsIgnoreCase(fileType)) {
                outFile = exportService.generateCsvToFile(job.getBatchId(), job.getTspFilter(), job.getDateFrom(), job.getDateTo(), p -> updateProgress(jobId, p));
                finalFileName = "Discrepancies_batch" + job.getBatchId() + ".csv";
                job.setFileName(finalFileName);
                job.setFilePath(outFile.getAbsolutePath());
                job.setFileSizeBytes(outFile.length());
            } else if ("PDF".equalsIgnoreCase(fileType)) {
                outFile = exportService.generatePdfToFile(job.getBatchId(), job.getTspFilter(), "TSP Discrepancy Report — Batch #" + job.getBatchId(), p -> updateProgress(jobId, p));
                finalFileName = "Discrepancies_batch" + job.getBatchId() + ".pdf";
                job.setFileName(finalFileName);
                job.setFilePath(outFile.getAbsolutePath());
                job.setFileSizeBytes(outFile.length());
            } else {
                throw new IllegalArgumentException("Unknown fileType: " + fileType);
            }

            job.setTotalRecords(discrepancyRepo.countByIngestionBatchId(job.getBatchId()));
            job.setProgressPct(100);
            job.setStatus(ReportJob.ReportStatus.COMPLETED);
            job.setCompletedAt(LocalDateTime.now());
            jobRepo.save(job);
            log.info("Report job {} COMPLETED: {}", jobId, job.getFileName());
            return CompletableFuture.completedFuture(job);

        } catch (Exception e) {
            log.error("Report job {} FAILED: {}", jobId, e.getMessage(), e);
            try {
                ReportJob failed = jobRepo.findById(jobId).orElse(null);
                if (failed != null) {
                    failed.setStatus(ReportJob.ReportStatus.FAILED);
                    failed.setErrorMessage(e.getMessage() != null ? e.getMessage().substring(0, Math.min(2000, e.getMessage().length())) : "Unknown error");
                    failed.setCompletedAt(LocalDateTime.now());
                    // cleanup temp file if any
                    if (failed.getFilePath() != null) {
                        try { Files.deleteIfExists(new File(failed.getFilePath()).toPath()); } catch (Exception ignored) {}
                    }
                    jobRepo.save(failed);
                }
            } catch (Exception ex) {
                log.error("Failed to update job failure status", ex);
            }
            return CompletableFuture.failedFuture(e);
        }
    }

    @Transactional
    public void updateProgress(Long jobId, int pct) {
        try {
            ReportJob j = jobRepo.findById(jobId).orElse(null);
            if (j != null && j.getStatus() == ReportJob.ReportStatus.PROCESSING) {
                j.setProgressPct(Math.min(95, pct));
                jobRepo.save(j);
            }
        } catch (Exception e) {
            log.debug("Progress update failed for job {}: {}", jobId, e.getMessage());
        }
    }

    public File getJobFile(Long jobId) {
        ReportJob job = jobRepo.findById(jobId).orElseThrow(() -> new RuntimeException("Job not found: " + jobId));
        if (job.getStatus() != ReportJob.ReportStatus.COMPLETED) throw new RuntimeException("Job not completed: " + job.getStatus());
        File f = new File(job.getFilePath());
        if (!f.exists()) throw new RuntimeException("Report file missing for job " + jobId);
        return f;
    }
}
