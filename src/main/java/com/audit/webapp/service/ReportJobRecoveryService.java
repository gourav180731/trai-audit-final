package com.audit.webapp.service;

import com.audit.webapp.entity.ReportJob;
import com.audit.webapp.repository.ReportJobRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.io.File;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.util.List;

@Component
@RequiredArgsConstructor
@Slf4j
public class ReportJobRecoveryService implements ApplicationRunner {

    private final ReportJobRepository jobRepo;

    @Override
    public void run(ApplicationArguments args) {
        recoverStaleJobs();
    }

    @Scheduled(fixedDelay = 300000) // every 5 min
    @Transactional
    public void recoverStaleJobs() {
        LocalDateTime threshold = LocalDateTime.now().minusMinutes(30);
        List<ReportJob> stale = jobRepo.findByStatus(ReportJob.ReportStatus.PROCESSING);
        for (ReportJob j : stale) {
            if (j.getStartedAt() != null && j.getStartedAt().isBefore(threshold)) {
                log.warn("Recovering stale PROCESSING job {} started at {}", j.getId(), j.getStartedAt());
                j.setStatus(ReportJob.ReportStatus.FAILED);
                j.setErrorMessage("Recovered as FAILED: job stuck in PROCESSING >30 min (likely crash/restart)");
                j.setCompletedAt(LocalDateTime.now());
                // cleanup orphan temp file if any
                if (j.getFilePath() != null) {
                    try { Files.deleteIfExists(new File(j.getFilePath()).toPath()); } catch (Exception ignored) {}
                }
                jobRepo.save(j);
            }
        }
        // Also recover QUEUED older than 60 min that never started (async pool rejected)
        List<ReportJob> queued = jobRepo.findByStatus(ReportJob.ReportStatus.QUEUED);
        LocalDateTime qThreshold = LocalDateTime.now().minusMinutes(60);
        for (ReportJob j : queued) {
            if (j.getCreatedAt() != null && j.getCreatedAt().isBefore(qThreshold)) {
                log.warn("Recovering stale QUEUED job {} created at {}", j.getId(), j.getCreatedAt());
                j.setStatus(ReportJob.ReportStatus.FAILED);
                j.setErrorMessage("Recovered as FAILED: QUEUED >60 min without processing (pool rejection or restart)");
                j.setCompletedAt(LocalDateTime.now());
                jobRepo.save(j);
            }
        }
    }
}
