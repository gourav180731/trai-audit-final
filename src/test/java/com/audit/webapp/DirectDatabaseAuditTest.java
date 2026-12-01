package com.audit.webapp;

import com.audit.webapp.dto.DatabaseConnectionProfile;
import com.audit.webapp.dto.DbConnectionTestResult;
import com.audit.webapp.dto.DiscrepancyRow;
import com.audit.webapp.entity.DiscrepancyRecord.DiscrepancyType;
import com.audit.webapp.entity.IngestionBatch;
import com.audit.webapp.repository.DiscrepancyRecordRepository;
import com.audit.webapp.service.AuditCheckEvaluator;
import com.audit.webapp.service.DirectDatabaseAuditService;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
class DirectDatabaseAuditTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired AuditCheckEvaluator evaluator;
    @Autowired DirectDatabaseAuditService directDbService;
    @Autowired DiscrepancyRecordRepository discRepo;

    @BeforeEach
    void setupSchema() {
        jdbc.execute("DROP SCHEMA IF EXISTS dm CASCADE");
        jdbc.execute("CREATE SCHEMA dm");
        jdbc.execute("""
            CREATE TABLE dm.t_tsp_sms_dissemination_statistics (
                id bigint PRIMARY KEY, identifier varchar(100), tsp_name varchar(50),
                start_time timestamp, end_time timestamp,
                total_subscribers bigint, total_delivery_success bigint, total_delivery_failure bigint, total_cell_count bigint,
                status varchar(100), entry_time timestamp, remarks_by_tsp varchar, tsp_remarks_received_timestamp timestamp,
                response1_received_timestamp timestamp, response2_received_timestamp timestamp, remarks_by_capplatform varchar,
                internal_testing_remarks varchar, sms_count_success bigint,
                prefetch_start_time timestamp, prefetch_end_time timestamp,
                prefetch_total_subscribers bigint, prefetch_total_delivery_success bigint, prefetch_total_delivery_failure bigint,
                prefetch_response2_received_timestamp timestamp, prefetch_sms_count_success bigint,
                delta_received varchar, charges varchar, total_expired bigint, sms_count_expired bigint
            )""");
        jdbc.execute("DELETE FROM discrepancy_records");
        jdbc.execute("DELETE FROM ingestion_batches");
        try { jdbc.execute("DELETE FROM generated_reports"); } catch (Exception ignored) {}
    }

    @Test
    void evaluatorDetectsAllCheckCategoriesFromMongoStyleDocuments() {
        LocalDateTime base = LocalDateTime.of(2026, 9, 1, 10, 0, 0);

        Document docCompleteFail = new Document("identifier", "ALERT-M1")
                .append("tspName", "BSNL")
                .append("status", "failed")
                .append("totalCellCount", 0L)
                .append("totalSubscribers", 0L);

        Document docDelayAndExpired = new Document("identifier", "ALERT-M2")
                .append("tspName", "Airtel")
                .append("status", "finished")
                .append("startTime", Date.from(Instant.parse("2026-09-01T10:00:00Z")))
                .append("endTime", Date.from(Instant.parse("2026-09-01T10:20:00Z")))
                .append("response1ReceivedTimestamp", Date.from(Instant.parse("2026-09-01T10:01:00Z")))
                .append("response2ReceivedTimestamp", Date.from(Instant.parse("2026-09-01T10:30:00Z"))) // 10m delay > 5m
                .append("totalCellCount", 100L)
                .append("totalSubscribers", 950L)
                .append("totalDeliverySuccess", 900L)
                .append("totalDeliveryFailure", 10L)
                .append("totalExpired", 10L) // non-zero expired + arithmetic mismatch (920 != 950)
                .append("prefetchStartTime", Date.from(Instant.parse("2026-09-01T08:00:00Z")))
                .append("prefetchEndTime", Date.from(Instant.parse("2026-09-01T09:30:00Z"))) // 90m > 60m MRAD
                .append("prefetchTotalSubscribers", 0L) // prefetch zero when total>0
                .append("deltaReceived", "yes");

        // Alert M2 second TSP so Check 6 triggers (Airtel 950/1000 = 95% vs 32.5% baseline!)
        Document docOtherTsp = new Document("identifier", "ALERT-M2")
                .append("tspName", "Reliance Jio")
                .append("status", "finished")
                .append("startTime", base.toString())
                .append("endTime", base.plusMinutes(10).toString())
                .append("response1ReceivedTimestamp", base.plusMinutes(1).toString())
                .append("response2ReceivedTimestamp", base.plusMinutes(12).toString())
                .append("totalCellCount", 50L)
                .append("totalSubscribers", 50L)
                .append("totalDeliverySuccess", 50L)
                .append("totalDeliveryFailure", 0L)
                .append("totalExpired", 0L);

        List<DiscrepancyRow> rows = List.of(
                mapDoc(docCompleteFail, 1L),
                mapDoc(docDelayAndExpired, 2L),
                mapDoc(docOtherTsp, 3L)
        );

        AuditCheckEvaluator.EvaluationSummary summary = evaluator.evaluate(rows, null, 99L, null);
        assertThat(summary.countCompleteFailure()).isEqualTo(1);
        assertThat(summary.countZeroSubWithoutCell()).isEqualTo(1);
        assertThat(summary.countFeedbackDelayExceeds()).isEqualTo(1);
        assertThat(summary.countPrefetchDurationBreach()).isEqualTo(1);
        assertThat(summary.countExpiredNonzero()).isEqualTo(1);
        assertThat(summary.countArithmeticMismatch()).isEqualTo(1);
        assertThat(summary.countPrefetchZero()).isEqualTo(1);
        assertThat(summary.countInordinateRatio()).isGreaterThanOrEqualTo(1);
        assertThat(summary.records()).extracting("discrepancyType")
                .contains(DiscrepancyType.COMPLETE_FAILURE, DiscrepancyType.FEEDBACK_DELAY_EXCEEDS_THRESHOLD,
                        DiscrepancyType.INORDINATE_SUBSCRIBER_RATIO, DiscrepancyType.EXPIRED_NONZERO);
    }

    @Test
    void externalJdbcDirectAuditPersistsRealDiscrepancies() {
        LocalDateTime base = LocalDateTime.of(2026, 9, 1, 12, 0, 0);
        jdbc.update("""
            INSERT INTO dm.t_tsp_sms_dissemination_statistics
            (id, identifier, tsp_name, start_time, end_time, total_subscribers, total_delivery_success, total_delivery_failure, total_cell_count, status, entry_time, response1_received_timestamp, response2_received_timestamp, total_expired)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """, 10L, "EXT-ALERT-1", "Airtel", base, base.plusMinutes(10), 100L, 90L, 10L, 50L, "finished", base,
                base.plusMinutes(1), base.plusMinutes(20), 0L); // 10 min delay (> 5 min)

        DatabaseConnectionProfile externalLike = DatabaseConnectionProfile.builder()
                .engine(DatabaseConnectionProfile.DbEngineType.POSTGRESQL_EXTERNAL)
                .pgJdbcUrl("jdbc:h2:mem:testdb;DB_CLOSE_DELAY=-1;MODE=PostgreSQL")
                .pgUsername("sa")
                .pgPassword("")
                .pgSchema("dm")
                .pgTable("t_tsp_sms_dissemination_statistics")
                .build();

        DbConnectionTestResult testRes = directDbService.testConnection(externalLike);
        assertThat(testRes.isConnected()).isTrue();
        assertThat(testRes.getRecordCount()).isEqualTo(1L);

        IngestionBatch batch = directDbService.runDirectAudit(externalLike, null, null, null, "junit-direct");
        assertThat(batch.getStatus()).isEqualTo(IngestionBatch.ProcessingStatus.COMPLETED);
        assertThat(batch.getCountFeedbackDelayExceeds()).isEqualTo(1);
        assertThat(discRepo.countByIngestionBatchId(batch.getId())).isGreaterThanOrEqualTo(1);
    }

    @Test
    void unreachableMongoDbFailsCleanlyWithRealError() {
        DatabaseConnectionProfile mongoProfile = DatabaseConnectionProfile.builder()
                .engine(DatabaseConnectionProfile.DbEngineType.MONGODB)
                .mongoUri("mongodb://127.0.0.1:27999/?serverSelectionTimeoutMS=500&connectTimeoutMS=500")
                .mongoDatabase("trai_audit")
                .mongoCollection("t_tsp_sms_dissemination_statistics")
                .build();

        DbConnectionTestResult res = directDbService.testConnection(mongoProfile);
        assertThat(res.isConnected()).isFalse();
        assertThat(res.getErrorMessage()).isNotBlank();
    }

    private DiscrepancyRow mapDoc(Document doc, long id) {
        Map<String, Object> lower = new LinkedHashMap<>();
        doc.forEach((k, v) -> lower.put(k.toLowerCase(), v));
        return directDbService.mapGenericMapToRow(lower, id);
    }
}
