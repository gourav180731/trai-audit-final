package com.audit.webapp.service;

import com.audit.webapp.dto.DatabaseConnectionProfile;
import com.audit.webapp.entity.DiscrepancyRecord;
import com.audit.webapp.entity.IngestionBatch;
import com.audit.webapp.repository.DiscrepancyRecordRepository;
import com.audit.webapp.repository.IngestionBatchRepository;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Real-Time Database Audit Watcher & SSE Broadcaster.
 * Continuously monitors the active PostgreSQL or MongoDB database for new/changed records,
 * automatically executes all TRAI compliance checks when changes are detected (or on demand),
 * and pushes live discrepancy updates to connected dashboards via Server-Sent Events (SSE).
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class RealTimeAuditService {

    private final DirectDatabaseAuditService directDbService;
    private final IngestionBatchRepository batchRepo;
    private final DiscrepancyRecordRepository discrepancyRepo;

    private final CopyOnWriteArrayList<SseEmitter> emitters = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "trai-realtime-audit-watcher");
        t.setDaemon(true);
        return t;
    });

    private final AtomicBoolean realtimeEnabled = new AtomicBoolean(true);
    private final AtomicInteger pollIntervalSeconds = new AtomicInteger(10);
    private final AtomicLong secondsSinceLastPoll = new AtomicLong(0);
    private final AtomicReference<String> lastObservedMarker = new AtomicReference<>("");
    private final AtomicLong lastObservedCount = new AtomicLong(-1L);
    private final AtomicBoolean scanInProgress = new AtomicBoolean(false);
    private final AtomicReference<LocalDateTime> lastScanTime = new AtomicReference<>();
    private final AtomicReference<String> lastStatusMessage = new AtomicReference<>("Real-time monitor active — watching direct DB");
    private final AtomicReference<Boolean> lastConnectionHealthy = new AtomicReference<>(true);

    @PostConstruct
    public void startWatcher() {
        // Initialize baseline marker without blocking startup too long
        scheduler.scheduleAtFixedRate(this::tick, 3, 2, TimeUnit.SECONDS);
        log.info("RealTimeAuditService watcher started (interval={}s, enabled={})",
                pollIntervalSeconds.get(), realtimeEnabled.get());
    }

    @PreDestroy
    public void shutdown() {
        scheduler.shutdownNow();
        for (SseEmitter emitter : emitters) {
            try { emitter.complete(); } catch (Exception ignored) {}
        }
        emitters.clear();
    }

    public SseEmitter subscribe() {
        SseEmitter emitter = new SseEmitter(0L);
        emitters.add(emitter);
        emitter.onCompletion(() -> emitters.remove(emitter));
        emitter.onTimeout(() -> emitters.remove(emitter));
        emitter.onError(e -> emitters.remove(emitter));

        try {
            emitter.send(SseEmitter.event()
                    .name("status")
                    .data(buildStatusSnapshot()));
        } catch (Exception e) {
            emitters.remove(emitter);
        }
        return emitter;
    }

    public void configure(boolean enabled, Integer intervalSeconds) {
        realtimeEnabled.set(enabled);
        if (intervalSeconds != null) {
            pollIntervalSeconds.set(Math.min(Math.max(intervalSeconds, 3), 300));
        }
        secondsSinceLastPoll.set(0);
        lastStatusMessage.set(enabled
                ? "Real-time auto-scan enabled (" + pollIntervalSeconds.get() + "s interval)"
                : "Real-time auto-scan paused (manual/on-demand active)");
        broadcastEvent("status", buildStatusSnapshot());
    }

    public void resetBaselineMarker() {
        lastObservedMarker.set("");
        lastObservedCount.set(-1L);
        secondsSinceLastPoll.set(pollIntervalSeconds.get());
    }

    /**
     * Trigger an immediate real-time scan against the active PostgreSQL or MongoDB source.
     */
    public IngestionBatch syncAndAuditNow(String triggeredBy) {
        if (!scanInProgress.compareAndSet(false, true)) {
            throw new IllegalStateException("A real-time audit scan is already in progress.");
        }
        try {
            DatabaseConnectionProfile profile = directDbService.getActiveProfile();
            DirectDatabaseAuditService.SourceProbe probe = directDbService.probeSource(profile);
            lastConnectionHealthy.set(probe.healthy());
            if (!probe.healthy()) {
                lastStatusMessage.set("Source unreachable: " + probe.error());
                broadcastEvent("status", buildStatusSnapshot());
                throw new RuntimeException("Database connection failed: " + probe.error());
            }

            lastObservedCount.set(probe.recordCount());
            lastObservedMarker.set(probe.latestMarker() != null ? probe.latestMarker() : "");
            secondsSinceLastPoll.set(0);

            IngestionBatch batch = directDbService.runDirectAudit(
                    profile, null, null, null,
                    triggeredBy != null ? triggeredBy : "realtime-sync");
            lastScanTime.set(LocalDateTime.now());
            lastStatusMessage.set(String.format("Synced %d rows (%s) → %d discrepancies found (Batch #%d)",
                    batch.getTotalTspRowsProcessed(),
                    profile.engineDisplayName(),
                    batch.getTotalDiscrepancyInstances(),
                    batch.getId()));

            broadcastEvent("audit_update", buildAuditPayload(batch));
            return batch;
        } finally {
            scanInProgress.set(false);
        }
    }

    private void tick() {
        try {
            if (!realtimeEnabled.get()) {
                return;
            }
            long elapsed = secondsSinceLastPoll.addAndGet(2);
            if (elapsed < pollIntervalSeconds.get()) {
                if (!emitters.isEmpty()) {
                    broadcastEvent("heartbeat", buildStatusSnapshot());
                }
                return;
            }
            secondsSinceLastPoll.set(0);

            if (!scanInProgress.compareAndSet(false, true)) {
                return;
            }
            try {
                DatabaseConnectionProfile profile = directDbService.getActiveProfile();
                DirectDatabaseAuditService.SourceProbe probe = directDbService.probeSource(profile);
                lastConnectionHealthy.set(probe.healthy());
                if (!probe.healthy()) {
                    lastStatusMessage.set("DB probe failed: " + probe.error());
                    broadcastEvent("status", buildStatusSnapshot());
                    return;
                }

                String marker = probe.latestMarker() != null ? probe.latestMarker() : "";
                boolean firstCheck = lastObservedCount.get() < 0;
                boolean changed = !firstCheck
                        && (probe.recordCount() != lastObservedCount.get()
                        || !marker.equals(lastObservedMarker.get()));

                lastObservedCount.set(probe.recordCount());
                lastObservedMarker.set(marker);
                lastScanTime.set(LocalDateTime.now());

                // Run full audit if source changed OR if there is no completed batch yet
                boolean noCompletedBatchYet = batchRepo.findTopByStatusOrderByIngestionTimeDesc(
                        IngestionBatch.ProcessingStatus.COMPLETED).isEmpty();

                if (changed || noCompletedBatchYet) {
                    IngestionBatch batch = directDbService.runDirectAudit(
                            profile, null, null, null,
                            changed ? "realtime-change-detect" : "realtime-initial");
                    lastStatusMessage.set(String.format("Real-time change detected → Batch #%d (%d discrepancies)",
                            batch.getId(), batch.getTotalDiscrepancyInstances()));
                    broadcastEvent("audit_update", buildAuditPayload(batch));
                } else {
                    lastStatusMessage.set(String.format("Live DB healthy · %d source rows monitored (no new delta)",
                            probe.recordCount()));
                    if (!emitters.isEmpty()) {
                        broadcastEvent("heartbeat", buildStatusSnapshot());
                    }
                }
            } finally {
                scanInProgress.set(false);
            }
        } catch (Exception e) {
            log.debug("Real-time watcher tick error: {}", e.getMessage());
            lastStatusMessage.set("Watcher error: " + e.getMessage());
        }
    }

    public Map<String, Object> buildStatusSnapshot() {
        DatabaseConnectionProfile profile = directDbService.getActiveProfile();
        IngestionBatch latest = batchRepo.findTopByStatusOrderByIngestionTimeDesc(
                IngestionBatch.ProcessingStatus.COMPLETED).orElse(null);

        Map<String, Object> map = new LinkedHashMap<>();
        map.put("realtimeEnabled", realtimeEnabled.get());
        map.put("pollIntervalSeconds", pollIntervalSeconds.get());
        map.put("nextScanInSeconds", Math.max(0, pollIntervalSeconds.get() - secondsSinceLastPoll.get()));
        map.put("scanInProgress", scanInProgress.get());
        map.put("healthy", Boolean.TRUE.equals(lastConnectionHealthy.get()));
        map.put("engine", profile.getEngine().name());
        map.put("engineDisplay", profile.engineDisplayName());
        map.put("target", profile.describeTarget());
        map.put("sourceRecordCount", lastObservedCount.get() >= 0 ? lastObservedCount.get() : null);
        map.put("lastScanTime", lastScanTime.get() != null ? lastScanTime.get().toString() : null);
        map.put("statusMessage", lastStatusMessage.get());
        if (latest != null) {
            map.put("latestBatchId", latest.getId());
            map.put("totalAlerts", latest.getTotalAlertsProcessed());
            map.put("totalRows", latest.getTotalTspRowsProcessed());
            map.put("totalDiscrepancies", latest.getTotalDiscrepancyInstances());
            map.put("alertsWithDiscrepancies", latest.getTotalAlertsWithDiscrepancies());
            map.put("lastAuditTime", latest.getIngestionTime() != null ? latest.getIngestionTime().toString() : null);
        }
        return map;
    }

    private Map<String, Object> buildAuditPayload(IngestionBatch batch) {
        Map<String, Object> map = buildStatusSnapshot();
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put("COMPLETE_FAILURE", safe(batch.getCountCompleteFailure()));
        counts.put("STATISTICS_PENDING", safe(batch.getCountStatisticsPending()));
        counts.put("ZERO_SUBSCRIBER_WITH_CELL_COUNT", safe(batch.getCountZeroSubscriberWithCellCount()));
        counts.put("ZERO_SUBSCRIBER_WITHOUT_CELL_COUNT", safe(batch.getCountZeroSubscriberWithoutCellCount()));
        counts.put("FEEDBACK_DELAY_EXCEEDS_THRESHOLD", safe(batch.getCountFeedbackDelayExceeds()));
        counts.put("PREFETCH_DURATION_MATRIX_BREACH", safe(batch.getCountPrefetchDurationBreach()));
        counts.put("TOTAL_DURATION_MATRIX_BREACH", safe(batch.getCountTotalDurationBreach()));
        counts.put("INORDINATE_SUBSCRIBER_RATIO", safe(batch.getCountInordinateRatio()));
        counts.put("EXPIRED_NONZERO", safe(batch.getCountExpiredNonzero()));
        counts.put("ARITHMETIC_MISMATCH", safe(batch.getCountArithmeticMismatch()));
        counts.put("DISSEMINATION_COMPLETED_ZERO_PREFETCH", safe(batch.getCountDisseminationCompletedZeroPrefetch()));
        map.put("checkCounts", counts);

        List<DiscrepancyRecord> recent = discrepancyRepo.findByIngestionBatchId(
                batch.getId(), PageRequest.of(0, 8, Sort.by(Sort.Direction.DESC, "id"))).getContent();
        List<Map<String, Object>> recentDtos = new ArrayList<>();
        for (DiscrepancyRecord r : recent) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", r.getId());
            row.put("alertId", r.getAlertId());
            row.put("tsp", r.getTsp());
            row.put("type", r.getDiscrepancyType() != null ? r.getDiscrepancyType().name() : "");
            row.put("severity", r.getSeverity());
            row.put("reason", r.getReason());
            recentDtos.add(row);
        }
        map.put("recentFindings", recentDtos);
        return map;
    }

    private void broadcastEvent(String eventName, Map<String, Object> data) {
        List<SseEmitter> dead = new ArrayList<>();
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(SseEmitter.event().name(eventName).data(data));
            } catch (Exception e) {
                dead.add(emitter);
            }
        }
        if (!dead.isEmpty()) {
            emitters.removeAll(dead);
        }
    }

    private static int safe(Integer v) {
        return v != null ? v : 0;
    }
}
