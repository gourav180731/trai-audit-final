package com.audit.webapp;

import com.audit.checks.Check3FeedbackDelay;
import com.audit.model.AlertGroup;
import com.audit.model.TspRow;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies the mandatory 5-minute (300s) feedback delay threshold.
 * Strictly > 300: 299 and 300 NOT flagged, 301 and 600 flagged.
 */
class FeedbackDelayThresholdTest {

    @Test
    void thresholdIs300Seconds() {
        assertThat(Check3FeedbackDelay.THRESHOLD_SECONDS).isEqualTo(300L);
        assertThat(Check3FeedbackDelay.THRESHOLD_SECONDS).isEqualTo(5 * 60);
    }

    @Test
    void strictlyGreaterThan5Minutes() {
        // Helper to build a minimal TspRow with given delay
        AlertGroup g = new AlertGroup();
        g.identifier = "ALERT-TEST";
        g.slNo = 1;
        g.state = "Test";
        g.alertCreationTime = "2026-01-01 10:00:00";

        TspRow row299 = new TspRow();
        row299.tsp = "Airtel";
        row299.feedbackDelaySeconds = 299;
        row299.feedbackDelayRaw = "4m 59s";
        row299.cellCountRaw = "100";
        g.tspRows = List.of(row299);

        TspRow row300 = new TspRow();
        row300.tsp = "Airtel";
        row300.feedbackDelaySeconds = 300;
        row300.feedbackDelayRaw = "5m 0s";
        row300.cellCountRaw = "100";

        TspRow row301 = new TspRow();
        row301.tsp = "Airtel";
        row301.feedbackDelaySeconds = 301;
        row301.feedbackDelayRaw = "5m 1s";
        row301.cellCountRaw = "100";

        TspRow row600 = new TspRow();
        row600.tsp = "Airtel";
        row600.feedbackDelaySeconds = 600;
        row600.feedbackDelayRaw = "10m 0s";
        row600.cellCountRaw = "100";

        // 299 -> NOT flagged
        AlertGroup g299 = copyGroup(g, row299);
        assertThat(Check3FeedbackDelay.run(List.of(g299)).stream().filter(r -> r.flagged).count()).isZero();

        // 300 -> NOT flagged (strict >)
        AlertGroup g300 = copyGroup(g, row300);
        assertThat(Check3FeedbackDelay.run(List.of(g300)).stream().filter(r -> r.flagged).count()).isZero();

        // 301 -> flagged
        AlertGroup g301 = copyGroup(g, row301);
        assertThat(Check3FeedbackDelay.run(List.of(g301)).stream().filter(r -> r.flagged).count()).isEqualTo(1);

        // 600 -> flagged
        AlertGroup g600 = copyGroup(g, row600);
        assertThat(Check3FeedbackDelay.run(List.of(g600)).stream().filter(r -> r.flagged).count()).isEqualTo(1);
    }

    @Test
    void liveThresholdFromConfigIs300() {
        // Verify AuditProperties default is 300
        var props = new com.audit.webapp.config.AuditProperties();
        assertThat(props.getThreshold().getFeedbackDelaySeconds()).isEqualTo(300L);
    }

    private static AlertGroup copyGroup(AlertGroup src, TspRow row) {
        AlertGroup g = new AlertGroup();
        g.identifier = src.identifier;
        g.slNo = src.slNo;
        g.state = src.state;
        g.alertCreationTime = src.alertCreationTime;
        g.tspRows = List.of(row);
        // required for Check3 to evaluate
        row.cellCountRaw = "100";
        return g;
    }
}
