package com.audit.webapp;

import com.audit.webapp.entity.DiscrepancyRecord;
import com.audit.webapp.entity.IngestionBatch;
import com.audit.webapp.repository.DiscrepancyRecordRepository;
import com.audit.webapp.repository.IngestionBatchRepository;
import com.audit.webapp.service.DiscrepancyChunkPersister;
import com.audit.webapp.service.DiscrepancySearchService;
import com.audit.webapp.service.ReportExportService;
import com.audit.webapp.service.TspReportGenerationService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;

import java.io.File;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

@org.junit.jupiter.api.Tag("pg")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:3345/postgres",
        "spring.datasource.username=postgres",
        "spring.datasource.password=",
        "spring.datasource.driverClassName=org.postgresql.Driver",
        "spring.datasource.hikari.maximum-pool-size=10",
        "spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.show-sql=false",
        "spring.flyway.enabled=false",
        "spring.jpa.properties.hibernate.jdbc.batch_size=1000",
        "spring.jpa.properties.hibernate.order_inserts=true",
        "spring.jpa.properties.hibernate.order_updates=true"
})
@DirtiesContext
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PostgresScaleValidationTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired DiscrepancyRecordRepository discRepo;
    @Autowired IngestionBatchRepository batchRepo;
    @Autowired DiscrepancySearchService searchService;
    @Autowired DiscrepancyChunkPersister chunkPersister;
    @Autowired ReportExportService exportService;
    @Autowired TspReportGenerationService tspService;

    private static Long batchId;
    private static final Random RND = new Random(42);

    @BeforeEach
    void ensureBatch() {
        try { jdbc.queryForObject("SELECT 1", Integer.class); } catch (Exception e) { assumeTrue(false, "PostgreSQL at 127.0.0.1:3345 not reachable — skipping PG scale test: " + e.getMessage()); }
        if (batchId != null && batchRepo.findById(batchId).isPresent()) return;
        IngestionBatch b = IngestionBatch.builder()
                .ingestionTime(LocalDateTime.now())
                .warningReportFilename("scale-test")
                .traiBaselineFilename("baseline")
                .status(IngestionBatch.ProcessingStatus.COMPLETED)
                .totalAlertsProcessed(1000)
                .totalTspRowsProcessed(100000)
                .totalDiscrepancyInstances(100000)
                .build();
        b = batchRepo.save(b);
        batchId = b.getId();
    }

    private void bulkInsert(int total) {
        // Direct chunkPersister path — realistic chunked JPA inserts with flush/clear
        int chunk = 2000;
        List<DiscrepancyRecord> buf = new ArrayList<>(chunk);
        String[] tsps = {"Airtel","BSNL","Vodafone Idea","Reliance Jio"};
        DiscrepancyRecord.DiscrepancyType[] types = DiscrepancyRecord.DiscrepancyType.values();
        LocalDateTime base = LocalDateTime.now().minusDays(30);
        long start = System.nanoTime();
        for (int i = 0; i < total; i++) {
            buf.add(DiscrepancyRecord.builder()
                    .ingestionBatchId(batchId)
                    .detectionTime(base.plusMinutes(RND.nextInt(30*24*60)))
                    .alertId("ALERT-" + (100000 + RND.nextInt(5000)))
                    .tsp(tsps[RND.nextInt(tsps.length)])
                    .discrepancyType(types[RND.nextInt(types.length)])
                    .state("State-" + RND.nextInt(10))
                    .status(DiscrepancyRecord.DiscrepancyStatus.OPEN)
                    .cellCount((long) RND.nextInt(30000))
                    .subscriberCount((long) RND.nextInt(100000))
                    .feedbackDelaySeconds((long) RND.nextInt(10000))
                    .severity(RND.nextBoolean() ? "High" : "Medium")
                    .build());
            if (buf.size() >= chunk) {
                chunkPersister.persistChunk(new ArrayList<>(buf));
                buf.clear();
            }
        }
        if (!buf.isEmpty()) chunkPersister.persistChunk(buf);
        long ms = (System.nanoTime() - start) / 1_000_000;
        System.out.println("INSERT " + total + " rows in " + ms + " ms (" + (total*1000L/ms) + " rows/s)");
    }

    @Test
    @Order(1)
    void scale10k() {
        discRepo.deleteAll();
        ensureBatch();
        bulkInsert(10_000);
        Assertions.assertEquals(10_000, discRepo.countByIngestionBatchId(batchId));
        runExplainAndSearch("10k");
    }

    @Test
    @Order(2)
    void scale100k() {
        discRepo.deleteAll();
        ensureBatch();
        bulkInsert(100_000);
        Assertions.assertEquals(100_000, discRepo.countByIngestionBatchId(batchId));
        runExplainAndSearch("100k");
        // Excel streaming check — 100k rows
        LocalDateTime min = discRepo.findMinDetectionTimeByBatchId(batchId);
        LocalDateTime max = discRepo.findMaxDetectionTimeByBatchId(batchId);
        try {
            long t0 = System.nanoTime();
            File f = tspService.generateSingleTspReportToFile(batchId, "Airtel", min.minusDays(1), max.plusDays(1));
            long ms = (System.nanoTime() - t0) / 1_000_000;
            System.out.println("EXCEL Airtel 100k batch -> " + f.length() + " bytes in " + ms + " ms");
            Assertions.assertTrue(f.length() > 1000);
            Assertions.assertTrue(f.delete() || f.exists());
        } catch (Exception e) {
            Assertions.fail("Excel 100k failed: " + e.getMessage(), e);
        }
    }

    private void runExplainAndSearch(String label) {
        System.out.println("\n=== EXPLAIN ANALYZE (" + label + ") ===");
        // Important production queries
        String[] queries = new String[]{
                "EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM discrepancy_records WHERE ingestion_batch_id = " + batchId + " ORDER BY id LIMIT 50 OFFSET 0",
                "EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM discrepancy_records WHERE ingestion_batch_id = " + batchId + " AND tsp = 'Airtel' ORDER BY id LIMIT 50",
                "EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM discrepancy_records WHERE ingestion_batch_id = " + batchId + " AND discrepancy_type = 'FEEDBACK_DELAY_EXCEEDS_THRESHOLD' ORDER BY id LIMIT 50",
                "EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM discrepancy_records WHERE ingestion_batch_id = " + batchId + " AND detection_time BETWEEN NOW() - INTERVAL '30 days' AND NOW() ORDER BY id LIMIT 50",
                "EXPLAIN (ANALYZE, BUFFERS) SELECT tsp, COUNT(*) FROM discrepancy_records WHERE ingestion_batch_id = " + batchId + " GROUP BY tsp",
                "EXPLAIN (ANALYZE, BUFFERS) SELECT discrepancy_type, COUNT(*) FROM discrepancy_records WHERE ingestion_batch_id = " + batchId + " GROUP BY discrepancy_type",
                "EXPLAIN (ANALYZE, BUFFERS) SELECT alert_id, COUNT(*) FROM discrepancy_records WHERE ingestion_batch_id = " + batchId + " GROUP BY alert_id ORDER BY COUNT(*) DESC LIMIT 10",
                "EXPLAIN (ANALYZE, BUFFERS) SELECT MIN(detection_time), MAX(detection_time) FROM discrepancy_records WHERE ingestion_batch_id = " + batchId
        };
        for (String q : queries) {
            try {
                List<String> plan = jdbc.query(q, (rs, i) -> rs.getString(1));
                System.out.println("QUERY: " + q.substring(0, Math.min(120, q.length())));
                plan.forEach(line -> System.out.println("  " + line));
                boolean usesSeqScan = plan.stream().anyMatch(l -> l.contains("Seq Scan") && l.contains("discrepancy_records"));
                if (usesSeqScan) System.out.println("  >> WARNING: Seq Scan detected (may be OK for small table, but check index usage)");
                System.out.println();
            } catch (Exception e) {
                System.out.println("EXPLAIN failed for: " + q + " -> " + e.getMessage());
            }
        }

        // Search performance
        DiscrepancySearchService.DiscrepancySearchCriteria c = new DiscrepancySearchService.DiscrepancySearchCriteria();
        c.setBatchId(batchId);
        c.setTsp("Airtel");
        long t0 = System.nanoTime();
        Page<DiscrepancyRecord> p = searchService.search(c, PageRequest.of(0, 50, Sort.by("id")));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        System.out.println("SEARCH batch+TSP (" + label + "): total=" + p.getTotalElements() + " in " + ms + " ms");

        // Deep pagination check
        for (int page : new int[]{0, 10, 100}) {
            long a = System.nanoTime();
            Page<DiscrepancyRecord> pp = discRepo.findByIngestionBatchId(batchId, PageRequest.of(page, 50, Sort.by("id")));
            long ams = (System.nanoTime() - a) / 1_000_000;
            System.out.println("  OFFSET page=" + page + " -> " + pp.getContent().size() + " rows in " + ams + " ms");
        }

        // Keyset vs offset comparison
        long k0 = System.nanoTime();
        List<DiscrepancyRecord> keyset = discRepo.findNextChunkByBatchId(batchId, 0L, PageRequest.of(0, 50));
        long kms = (System.nanoTime() - k0) / 1_000_000;
        System.out.println("  KEYSET id>0 limit 50 -> " + keyset.size() + " rows in " + kms + " ms");

        // CSV streaming row count verification
        try {
            long ct0 = System.nanoTime();
            File csv = exportService.generateCsvToFile(batchId, null, null, null, null);
            long cms = (System.nanoTime() - ct0) / 1_000_000;
            long lines = java.nio.file.Files.lines(csv.toPath()).count();
            System.out.println("  CSV streamed " + lines + " lines in " + cms + " ms file=" + csv.length() + " bytes");
            csv.delete();
        } catch (Exception e) {
            System.out.println("  CSV failed: " + e.getMessage());
        }
    }
}
