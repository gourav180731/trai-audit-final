package com.audit.webapp.service;

import com.audit.webapp.config.AuditProperties;
import com.audit.webapp.config.MradConfig;
import com.audit.webapp.dto.DiscrepancyRow;
import com.audit.webapp.entity.DiscrepancyRecord;
import com.audit.webapp.entity.DiscrepancyRecord.DiscrepancyStatus;
import com.audit.webapp.entity.DiscrepancyRecord.DiscrepancyType;
import com.audit.webapp.entity.IngestionBatch;
import com.audit.webapp.util.DisseminationStatus;
import com.audit.webapp.util.TspNormalizer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;

/**
 * Unified TRAI discrepancy detection evaluator operating on normalized source rows
 * from any direct database engine (PostgreSQL or MongoDB).
 * Applies the exact same 11 compliance checks, MRAD bands, and thresholds as LiveDiscrepancyService.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class AuditCheckEvaluator {

    public static final Map<String, Double> DEFAULT_TRAI_BASELINE_SHARES = Map.of(
            "reliance jio", 38.5,
            "airtel", 32.5,
            "vodafone idea", 19.5,
            "bsnl", 8.0,
            "mtnl", 1.5
    );

    private final AuditProperties props;
    private final MradConfig mrad;

    public record EvaluationSummary(
            List<DiscrepancyRecord> records,
            int totalAlerts,
            int totalRows,
            int countCompleteFailure,
            int countZeroSubWithCell,
            int countZeroSubWithoutCell,
            int countStatisticsPending,
            int countFeedbackDelayExceeds,
            int countPrefetchDurationBreach,
            int countTotalDurationBreach,
            int countInordinateRatio,
            int countExpiredNonzero,
            int countArithmeticMismatch,
            int countPrefetchZero
    ) {}

    /**
     * Evaluate all 11 checks on normalized source rows (already date-filtered if requested).
     * tspFilter applies after alert-level totals are computed for Check 6 so subscriber shares remain accurate.
     */
    public EvaluationSummary evaluate(
            List<DiscrepancyRow> sourceRows,
            String tspFilter,
            Long batchId,
            Map<String, Double> customBaselineShares) {

        Map<String, Double> baseline = (customBaselineShares != null && !customBaselineShares.isEmpty())
                ? customBaselineShares
                : DEFAULT_TRAI_BASELINE_SHARES;

        String normalizedFilter = (tspFilter != null && !tspFilter.isBlank())
                ? TspNormalizer.normalizedKey(tspFilter)
                : null;

        // Precompute alert-level total subscribers across all TSPs for Check 6
        Map<String, Long> alertTotalSubscribers = new HashMap<>();
        for (DiscrepancyRow r : sourceRows) {
            if (r.getIdentifier() != null && r.getTotalSubscribers() != null && r.getTotalSubscribers() > 0) {
                alertTotalSubscribers.merge(r.getIdentifier(), r.getTotalSubscribers(), Long::sum);
            }
        }

        List<DiscrepancyRow> filteredRows = new ArrayList<>();
        Set<String> distinctAlerts = new HashSet<>();
        Set<String> unknownStatuses = new HashSet<>();

        for (DiscrepancyRow r : sourceRows) {
            if (r.getStatus() != null && !DisseminationStatus.isKnown(r.getStatus())) {
                unknownStatuses.add(r.getStatus());
            }
            String normTsp = r.getTspName() != null ? TspNormalizer.normalizedKey(r.getTspName()) : "";
            if (normalizedFilter != null && !normalizedFilter.equals(normTsp)) {
                continue;
            }
            filteredRows.add(r);
            if (r.getIdentifier() != null && !r.getIdentifier().isBlank()) {
                distinctAlerts.add(r.getIdentifier());
            }
        }

        for (String status : unknownStatuses) {
            log.warn("UNKNOWN_STATUS encountered in direct DB source: '{}'", status);
        }

        long delayThreshold = props.getThreshold().getFeedbackDelaySeconds();
        double ratioThresholdPct = props.getThreshold().getSubscriberRatioDeviationPct();

        List<DiscrepancyRecord> out = new ArrayList<>();
        int c1 = 0, c2 = 0, c2a = 0, c2b = 0, c3 = 0, c4 = 0, c5 = 0, c6 = 0, c7a = 0, c7b = 0, c8 = 0;

        for (DiscrepancyRow r : filteredRows) {
            boolean allNullTimestamps = r.getStartTime() == null
                    && r.getEndTime() == null
                    && r.getResponse1ReceivedTimestamp() == null
                    && r.getResponse2ReceivedTimestamp() == null;

            // Check 1: Complete dissemination failure
            if (allNullTimestamps) {
                c1++;
                out.add(toRecord(copyWithCheck(r, "COMPLETE_FAILURE",
                        "All timestamps NULL", "Dissemination lifecycle timestamps", "complete failure",
                        "TSP never engaged — all timestamps NULL",
                        "Lifecycle timestamps all NULL — complete failure"), batchId));
            }

            // Check 2: Feedback / delta not received
            if (r.getEndTime() != null && !allNullTimestamps &&
                    (r.getResponse2ReceivedTimestamp() == null
                            || (r.getPrefetchStartTime() != null
                            && (r.getDeltaReceived() == null || !"yes".equalsIgnoreCase(r.getDeltaReceived().trim()))))) {
                c2++;
                out.add(toRecord(copyWithCheck(r, "FEEDBACK_NOT_RECEIVED",
                        r.getResponse2ReceivedTimestamp() == null ? "response2=NULL" : "delta_received=" + r.getDeltaReceived(),
                        "response2 received and delta_received='yes'",
                        "pending",
                        "Window closed (end_time present) but response2/delta missing",
                        "response2_received_timestamp NULL or delta_received != 'yes' with prefetch present"), batchId));
            }

            // Check 2a: Zero Subscriber WITH Cell Count
            if (r.getTotalCellCount() != null && r.getTotalCellCount() > 0
                    && r.getTotalSubscribers() != null && r.getTotalSubscribers() == 0) {
                c2a++;
                out.add(toRecord(copyWithCheck(r, "ZERO_SUBSCRIBER_WITH_CELL",
                        "Subscriber Count = 0",
                        "Subscriber Count > 0 when Cell Count present",
                        "0 vs " + r.getTotalCellCount() + " cells",
                        "TSP counted cells but reported zero subscribers — data inconsistency",
                        "Cell Count >0 and Subscriber Count =0 (actual zero, not NULL/missing)"), batchId));
            }

            // Check 2b: Zero Subscriber WITHOUT Cell Count
            if ((r.getTotalCellCount() == null || r.getTotalCellCount() == 0)
                    && r.getTotalSubscribers() != null && r.getTotalSubscribers() == 0) {
                c2b++;
                out.add(toRecord(copyWithCheck(r, "ZERO_SUBSCRIBER_WITHOUT_CELL",
                        "Both zero/missing",
                        "Cell Count and Subscriber Count",
                        "0 / 0",
                        "Both Cell Count and Subscriber Count are zero/missing — overlaps with Complete Failure (intentional)",
                        "Cell Count NULL/0 and Subscriber Count =0; legitimately also Complete Failure if timestamps also NULL"), batchId));
            }

            // Check 3: Feedback delay > threshold
            if (r.getEndTime() != null && r.getResponse2ReceivedTimestamp() != null) {
                long secs = Duration.between(r.getEndTime(), r.getResponse2ReceivedTimestamp()).getSeconds();
                if (secs > delayThreshold) {
                    c3++;
                    long excess = secs - delayThreshold;
                    out.add(toRecord(copyWithCheck(r, "FEEDBACK_DELAY",
                            formatDuration(secs) + " (" + secs + "s)",
                            "<= " + (delayThreshold / 60) + " min",
                            "+" + formatDuration(excess) + " (" + excess + "s)",
                            "Feedback received > " + (delayThreshold / 60) + " min after window closed",
                            "Threshold " + delayThreshold + "s is configurable via audit.threshold.feedback-delay-seconds"), batchId));
                }
            }

            // Check 4: Prefetch duration vs MRAD
            if (r.getPrefetchStartTime() != null && r.getPrefetchEndTime() != null && r.getTotalCellCount() != null) {
                long durSecs = Duration.between(r.getPrefetchStartTime(), r.getPrefetchEndTime()).getSeconds();
                long cells = r.getTotalCellCount();
                if (mrad.isBeyondMatrix(cells)) {
                    c4++;
                    out.add(toRecord(copyWithCheck(r, "PREFETCH_DURATION",
                            formatDuration(durSecs) + " (" + durSecs + "s)",
                            "No defined MRAD band for >30k cells",
                            "beyond matrix",
                            "Cell count " + cells + " is beyond defined MRAD matrix (>30k) — flag for manual review",
                            "Beyond matrix — verify threshold manually. Bucket=" + mrad.bucketLabel(cells)), batchId));
                } else {
                    long thrSecs = mrad.thresholdSeconds(cells);
                    if (durSecs > thrSecs) {
                        c4++;
                        long excess = durSecs - thrSecs;
                        out.add(toRecord(copyWithCheck(r, "PREFETCH_DURATION",
                                formatDuration(durSecs) + " (" + durSecs + "s)",
                                "<= " + mrad.thresholdMinutes(cells) + " min (bucket " + mrad.bucketLabel(cells) + ")",
                                "+" + formatDuration(excess) + " (" + excess + "s)",
                                "Prefetch duration exceeds MRAD threshold for " + mrad.bucketLabel(cells) + " cell bucket",
                                null), batchId));
                    }
                }
            }

            // Check 5: Total dissemination duration vs MRAD
            if (r.getStartTime() != null && r.getEndTime() != null && r.getTotalCellCount() != null) {
                long durSecs = Duration.between(r.getStartTime(), r.getEndTime()).getSeconds();
                long cells = r.getTotalCellCount();
                if (mrad.isBeyondMatrix(cells)) {
                    c5++;
                    out.add(toRecord(copyWithCheck(r, "TOTAL_DURATION",
                            formatDuration(durSecs) + " (" + durSecs + "s)",
                            "No defined MRAD band for >30k cells",
                            "beyond matrix",
                            "Cell count " + cells + " beyond MRAD matrix (>30k) — manual review",
                            "Beyond matrix bucket=" + mrad.bucketLabel(cells)), batchId));
                } else {
                    long thrSecs = mrad.thresholdSeconds(cells);
                    if (durSecs > thrSecs) {
                        c5++;
                        long excess = durSecs - thrSecs;
                        out.add(toRecord(copyWithCheck(r, "TOTAL_DURATION",
                                formatDuration(durSecs) + " (" + durSecs + "s)",
                                "<= " + mrad.thresholdMinutes(cells) + " min (bucket " + mrad.bucketLabel(cells) + ")",
                                "+" + formatDuration(excess) + " (" + excess + "s)",
                                "Total dissemination duration exceeds MRAD threshold for " + mrad.bucketLabel(cells) + " bucket",
                                null), batchId));
                    }
                }
            }

            // Check 6: Inordinate subscriber ratio
            if (r.getTotalSubscribers() != null && r.getTotalSubscribers() > 0 && r.getIdentifier() != null) {
                long totalAlertSubs = alertTotalSubscribers.getOrDefault(r.getIdentifier(), 0L);
                if (totalAlertSubs > 0) {
                    String normTsp = r.getTspName() != null ? TspNormalizer.normalizedKey(r.getTspName()) : "";
                    Double basePct = baseline.get(normTsp);
                    if (basePct != null) {
                        double reportPct = (r.getTotalSubscribers() * 100.0) / totalAlertSubs;
                        double deviation = reportPct - basePct;
                        if (Math.abs(deviation) > ratioThresholdPct) {
                            c6++;
                            out.add(toRecord(copyWithCheck(r, "INORDINATE_RATIO",
                                    String.format(Locale.ROOT, "%.1f%% (%d / %d subs)", reportPct, r.getTotalSubscribers(), totalAlertSubs),
                                    String.format(Locale.ROOT, "%.1f%% ± %.1f%% (TRAI baseline)", basePct, ratioThresholdPct),
                                    String.format(Locale.ROOT, "%+.1f%%", deviation),
                                    String.format(Locale.ROOT, "Subscriber ratio deviates by %+.1f%% from TRAI baseline", deviation),
                                    "Baseline reference: " + basePct + "%, deviation threshold: " + ratioThresholdPct + "%"), batchId));
                        }
                    }
                }
            }

            // Check 7a: Expired non-zero
            long totalExp = r.getTotalExpired() != null ? r.getTotalExpired() : 0L;
            long smsExp = r.getSmsCountExpired() != null ? r.getSmsCountExpired() : 0L;
            if (totalExp > 0 || smsExp > 0) {
                c7a++;
                out.add(toRecord(copyWithCheck(r, "EXPIRED_NONZERO",
                        "total_expired=" + r.getTotalExpired() + ", sms_count_expired=" + r.getSmsCountExpired(),
                        "0 (all subscribers should receive before expiry)",
                        String.valueOf(totalExp),
                        "Alert expired before full dissemination (total_expired or sms_count_expired > 0)",
                        "status='" + r.getStatus() + "' is lifecycle marker, not outcome — expired is still flagged even if status=finished"), batchId));
            }

            // Check 7b: Arithmetic mismatch
            if (r.getTotalSubscribers() != null) {
                long suc = r.getTotalDeliverySuccess() != null ? r.getTotalDeliverySuccess() : 0L;
                long fail = r.getTotalDeliveryFailure() != null ? r.getTotalDeliveryFailure() : 0L;
                long lhs = suc + fail + totalExp;
                long rhs = r.getTotalSubscribers();
                if (lhs != rhs) {
                    c7b++;
                    out.add(toRecord(copyWithCheck(r, "ARITHMETIC_MISMATCH",
                            lhs + " (success " + r.getTotalDeliverySuccess() + " + failure " + r.getTotalDeliveryFailure() + " + expired " + r.getTotalExpired() + ")",
                            rhs + " (total_subscribers)",
                            String.valueOf(lhs - rhs),
                            "Data integrity: success+failure+expired != total_subscribers",
                            "Hypothesis: success+failure+expired ≈ total_subscribers — not guaranteed invariant, flagged for review"), batchId));
                }
            }

            // Check 8: Completed but pre-fetch zero
            if (r.getTotalSubscribers() != null && r.getTotalSubscribers() > 0
                    && r.getPrefetchTotalSubscribers() != null && r.getPrefetchTotalSubscribers() == 0
                    && r.getPrefetchStartTime() != null) {
                c8++;
                out.add(toRecord(copyWithCheck(r, "PREFETCH_ZERO",
                        "prefetch_total_subscribers=0",
                        "prefetch_total_subscribers >0 when total_subscribers=" + r.getTotalSubscribers(),
                        "0 vs " + r.getTotalSubscribers(),
                        "Dissemination shows completed (total_subscribers>0) but pre-fetch count is zero — inconsistency",
                        "prefetch_total_subscribers =0 while total_subscribers >0; indicates pre-fetch snapshot missing subscribers"), batchId));
            }
        }

        return new EvaluationSummary(
                out,
                distinctAlerts.size(),
                filteredRows.size(),
                c1, c2a, c2b, c2, c3, c4, c5, c6, c7a, c7b, c8
        );
    }

    public void applySummaryToBatch(IngestionBatch batch, EvaluationSummary s, long persistedCount, Long distinctAlertsWithDisc) {
        batch.setTotalAlertsProcessed(s.totalAlerts());
        batch.setTotalTspRowsProcessed(s.totalRows());
        batch.setTotalDiscrepancyInstances((int) persistedCount);
        batch.setTotalAlertsWithDiscrepancies(distinctAlertsWithDisc != null ? distinctAlertsWithDisc.intValue() : 0);
        batch.setCountCompleteFailure(s.countCompleteFailure());
        batch.setCountZeroSubscriberWithCellCount(s.countZeroSubWithCell());
        batch.setCountZeroSubscriberWithoutCellCount(s.countZeroSubWithoutCell());
        batch.setCountDisseminationCompletedZeroPrefetch(s.countPrefetchZero());
        batch.setCountStatisticsPending(s.countStatisticsPending());
        batch.setCountFeedbackDelayExceeds(s.countFeedbackDelayExceeds());
        batch.setCountPrefetchDurationBreach(s.countPrefetchDurationBreach());
        batch.setCountTotalDurationBreach(s.countTotalDurationBreach());
        batch.setCountInordinateRatio(s.countInordinateRatio());
        batch.setCountExpiredNonzero(s.countExpiredNonzero());
        batch.setCountArithmeticMismatch(s.countArithmeticMismatch());
        batch.setCountDisseminatedAfterExpiry(0);
    }

    private DiscrepancyRow copyWithCheck(
            DiscrepancyRow src,
            String checkType,
            String actual,
            String expected,
            String deviation,
            String reason,
            String note) {
        return DiscrepancyRow.builder()
                .sourceRowId(src.getSourceRowId())
                .identifier(src.getIdentifier())
                .tspName(src.getTspName())
                .tspNameCanonical(src.getTspNameCanonical())
                .status(src.getStatus())
                .startTime(src.getStartTime())
                .endTime(src.getEndTime())
                .entryTime(src.getEntryTime())
                .totalSubscribers(src.getTotalSubscribers())
                .totalCellCount(src.getTotalCellCount())
                .remarksByCapplatform(src.getRemarksByCapplatform())
                .remarksByTsp(src.getRemarksByTsp())
                .response1ReceivedTimestamp(src.getResponse1ReceivedTimestamp())
                .response2ReceivedTimestamp(src.getResponse2ReceivedTimestamp())
                .deltaReceived(src.getDeltaReceived())
                .prefetchStartTime(src.getPrefetchStartTime())
                .prefetchEndTime(src.getPrefetchEndTime())
                .prefetchTotalSubscribers(src.getPrefetchTotalSubscribers())
                .totalDeliverySuccess(src.getTotalDeliverySuccess())
                .totalDeliveryFailure(src.getTotalDeliveryFailure())
                .totalExpired(src.getTotalExpired())
                .smsCountSuccess(src.getSmsCountSuccess())
                .smsCountExpired(src.getSmsCountExpired())
                .checkType(checkType)
                .actualValue(actual != null ? actual : "")
                .expectedValue(expected != null ? expected : "")
                .deviation(deviation != null ? deviation : "")
                .reason(reason)
                .note(note)
                .build();
    }

    private DiscrepancyRecord toRecord(DiscrepancyRow r, Long batchId) {
        String tsp = r.getTspNameCanonical() != null
                ? r.getTspNameCanonical()
                : TspNormalizer.canonical(r.getTspName());
        if (tsp == null || tsp.isBlank()) tsp = "UNKNOWN";

        String alertId = (r.getIdentifier() != null && !r.getIdentifier().isBlank())
                ? r.getIdentifier()
                : "UNKNOWN";

        return DiscrepancyRecord.builder()
                .ingestionBatchId(batchId)
                .detectionTime(LocalDateTime.now())
                .alertId(alertId)
                .tsp(tsp)
                .discrepancyType(mapCheckType(r.getCheckType()))
                .state("")
                .event(r.getStatus())
                .alertCreationTime(r.getStartTime() != null ? r.getStartTime().toString() : null)
                .areaDescription(r.getRemarksByCapplatform())
                .relevantParameters(buildRelevantParams(r))
                .actualValue(truncate(r.getActualValue(), 200))
                .expectedValue(truncate(r.getExpectedValue(), 200))
                .deviation(truncate(r.getDeviation(), 200))
                .reason(r.getReason())
                .note(r.getNote())
                .cellCount(r.getTotalCellCount())
                .subscriberCount(r.getTotalSubscribers())
                .smsCount(r.getSmsCountSuccess())
                .disseminationDurationSeconds(computeDuration(r.getStartTime(), r.getEndTime()))
                .feedbackDelaySeconds(computeDuration(r.getEndTime(), r.getResponse2ReceivedTimestamp()))
                .severity(mapSeverity(r.getCheckType()))
                .priority(mapPriority(r.getCheckType()))
                .district("Data unavailable")
                .alertAuthorizingAgency("Data unavailable")
                .status(DiscrepancyStatus.OPEN)
                .sourceRowId(r.getSourceRowId())
                .build();
    }

    private DiscrepancyType mapCheckType(String checkType) {
        return switch (checkType) {
            case "COMPLETE_FAILURE" -> DiscrepancyType.COMPLETE_FAILURE;
            case "FEEDBACK_NOT_RECEIVED" -> DiscrepancyType.STATISTICS_PENDING;
            case "ZERO_SUBSCRIBER_WITH_CELL" -> DiscrepancyType.ZERO_SUBSCRIBER_WITH_CELL_COUNT;
            case "ZERO_SUBSCRIBER_WITHOUT_CELL" -> DiscrepancyType.ZERO_SUBSCRIBER_WITHOUT_CELL_COUNT;
            case "FEEDBACK_DELAY" -> DiscrepancyType.FEEDBACK_DELAY_EXCEEDS_THRESHOLD;
            case "PREFETCH_DURATION" -> DiscrepancyType.PREFETCH_DURATION_MATRIX_BREACH;
            case "TOTAL_DURATION" -> DiscrepancyType.TOTAL_DURATION_MATRIX_BREACH;
            case "INORDINATE_RATIO" -> DiscrepancyType.INORDINATE_SUBSCRIBER_RATIO;
            case "EXPIRED_NONZERO" -> DiscrepancyType.EXPIRED_NONZERO;
            case "ARITHMETIC_MISMATCH" -> DiscrepancyType.ARITHMETIC_MISMATCH;
            case "PREFETCH_ZERO" -> DiscrepancyType.DISSEMINATION_COMPLETED_ZERO_PREFETCH;
            default -> DiscrepancyType.COMPLETE_FAILURE;
        };
    }

    private String mapSeverity(String checkType) {
        return switch (checkType) {
            case "COMPLETE_FAILURE", "EXPIRED_NONZERO" -> "Critical";
            case "FEEDBACK_DELAY", "TOTAL_DURATION", "PREFETCH_DURATION", "ARITHMETIC_MISMATCH" -> "High";
            case "FEEDBACK_NOT_RECEIVED", "ZERO_SUBSCRIBER_WITH_CELL", "ZERO_SUBSCRIBER_WITHOUT_CELL", "PREFETCH_ZERO" -> "Medium";
            case "INORDINATE_RATIO" -> "Low";
            default -> "Medium";
        };
    }

    private String mapPriority(String checkType) {
        return switch (checkType) {
            case "COMPLETE_FAILURE", "EXPIRED_NONZERO", "FEEDBACK_DELAY", "TOTAL_DURATION" -> "High";
            default -> "Medium";
        };
    }

    private static Long computeDuration(LocalDateTime a, LocalDateTime b) {
        if (a == null || b == null) return null;
        return Duration.between(a, b).getSeconds();
    }

    private static String formatDuration(long secs) {
        long h = secs / 3600, m = (secs % 3600) / 60, s = secs % 60;
        if (h > 0) return String.format("%dh %02dm %02ds", h, m, s);
        if (m > 0) return String.format("%dm %02ds", m, s);
        return s + "s";
    }

    private static String buildRelevantParams(DiscrepancyRow r) {
        String remarks = r.getRemarksByCapplatform() != null
                ? r.getRemarksByCapplatform().substring(0, Math.min(200, r.getRemarksByCapplatform().length()))
                : "";
        return "identifier=" + r.getIdentifier()
                + ", tsp=" + r.getTspName()
                + ", status=" + r.getStatus()
                + ", start_time=" + r.getStartTime()
                + ", end_time=" + r.getEndTime()
                + ", response2=" + r.getResponse2ReceivedTimestamp()
                + ", cell_count=" + r.getTotalCellCount()
                + ", subscribers=" + r.getTotalSubscribers()
                + ", remarks_by_capplatform=" + remarks;
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }
}
