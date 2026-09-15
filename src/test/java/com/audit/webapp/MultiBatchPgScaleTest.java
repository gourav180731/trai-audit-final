package com.audit.webapp;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;

import java.time.LocalDateTime;
import java.util.List;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:3345/postgres",
        "spring.datasource.username=postgres",
        "spring.datasource.password=",
        "spring.datasource.driverClassName=org.postgresql.Driver",
        "spring.datasource.hikari.maximum-pool-size=10",
        "spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect",
        "spring.jpa.hibernate.ddl-auto=create",
        "spring.jpa.show-sql=false",
        "spring.flyway.enabled=false"
})
@org.junit.jupiter.api.Tag("pg")
@DirtiesContext
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class MultiBatchPgScaleTest {

    @Autowired JdbcTemplate jdbc;

    @Test
    @Order(1)
    void multiBatch_500k_and_explain() {
        // Ensure schema exists for dm (required by hibernate create)
        try { jdbc.execute("CREATE SCHEMA IF NOT EXISTS dm"); } catch (Exception ignored) {}
        // Clean
        jdbc.execute("TRUNCATE discrepancy_records, ingestion_batches, report_jobs, generated_reports CASCADE");
        // Create 5 batches
        for (int b=1; b<=5; b++) {
            jdbc.update("INSERT INTO ingestion_batches (ingestion_time, warning_report_filename, trai_baseline_filename, status, total_alerts_processed, total_tsp_rows_processed, total_discrepancy_instances, total_alerts_with_discrepancies) VALUES (NOW(), ?, ?, 'COMPLETED', 1000, 100000, 100000, 500)", "batch"+b+".xlsx", "base"+b+".xlsx");
        }
        List<Long> batchIds = jdbc.queryForList("SELECT id FROM ingestion_batches ORDER BY id", Long.class);
        System.out.println("Batches: " + batchIds);
        // Fast insert 100k per batch = 500k total via generate_series (native, no JPA)
        long t0 = System.nanoTime();
        for (Long bid : batchIds) {
            String sql = """
                INSERT INTO discrepancy_records (alert_id, tsp, discrepancy_type, detection_time, state, status, ingestion_batch_id, cell_count, subscriber_count, feedback_delay_seconds, severity)
                SELECT 'ALERT-' || (100000 + (g % 5000)),
                       (ARRAY['Airtel','BSNL','Vodafone Idea','Reliance Jio'])[1 + (g % 4)],
                       (ARRAY['COMPLETE_FAILURE','FEEDBACK_DELAY_EXCEEDS_THRESHOLD','PREFETCH_DURATION_MATRIX_BREACH','TOTAL_DURATION_MATRIX_BREACH','INORDINATE_SUBSCRIBER_RATIO','EXPIRED_NONZERO','ARITHMETIC_MISMATCH','STATISTICS_PENDING','DELTA_PENDING','ZERO_SUBSCRIBER_WITH_CELL_COUNT'])[1 + (g % 10)],
                       NOW() - ((g % 43200) || ' minutes')::interval,
                       'State-' || (g % 10),
                       'OPEN',
                       %d,
                       (g % 30000),
                       (g % 100000),
                       (g % 10000),
                       CASE WHEN g%%2=0 THEN 'High' ELSE 'Medium' END
                FROM generate_series(1,100000) g
                """.formatted(bid);
            jdbc.execute(sql);
            System.out.println("Inserted 100k for batch " + bid);
        }
        long ms = (System.nanoTime()-t0)/1_000_000;
        System.out.println("500k INSERT via generate_series in " + ms + " ms");

        long total = jdbc.queryForObject("SELECT COUNT(*) FROM discrepancy_records", Long.class);
        System.out.println("TOTAL discrepancy_records = " + total);

        // ANALYZE for planner
        jdbc.execute("ANALYZE discrepancy_records");

        // Heap / temp usage
        System.out.println("\n=== SHARED BUFFERS & HEAP ===");
        System.out.println("pg_size: " + jdbc.queryForObject("SELECT pg_size_pretty(pg_total_relation_size('discrepancy_records'))", String.class));

        // EXPLAIN at 500k
        String[] explains = {
            "EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM discrepancy_records WHERE ingestion_batch_id = " + batchIds.get(0) + " ORDER BY id LIMIT 50",
            "EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM discrepancy_records WHERE ingestion_batch_id = " + batchIds.get(0) + " AND tsp = 'Airtel' ORDER BY id LIMIT 50",
            "EXPLAIN (ANALYZE, BUFFERS) SELECT tsp, COUNT(*) FROM discrepancy_records WHERE ingestion_batch_id = " + batchIds.get(0) + " GROUP BY tsp",
            "EXPLAIN (ANALYZE, BUFFERS) SELECT discrepancy_type, COUNT(*) FROM discrepancy_records WHERE ingestion_batch_id = " + batchIds.get(0) + " GROUP BY discrepancy_type",
            "EXPLAIN (ANALYZE, BUFFERS) SELECT alert_id, COUNT(*) FROM discrepancy_records WHERE ingestion_batch_id = " + batchIds.get(0) + " GROUP BY alert_id ORDER BY COUNT(*) DESC LIMIT 10",
            "EXPLAIN (ANALYZE, BUFFERS) SELECT MIN(detection_time), MAX(detection_time) FROM discrepancy_records WHERE ingestion_batch_id = " + batchIds.get(0),
            "EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM discrepancy_records WHERE ingestion_batch_id = " + batchIds.get(2) + " AND discrepancy_type = 'COMPLETE_FAILURE' ORDER BY id LIMIT 50"
        };
        for (String q : explains) {
            System.out.println("\nQUERY: " + q.substring(0, Math.min(120,q.length())));
            List<String> plan = jdbc.query(q, (rs,i)->rs.getString(1));
            plan.forEach(l->System.out.println("  "+l));
            boolean spill = plan.stream().anyMatch(l->l.contains("Disk:") || l.contains("temp"));
            if (spill) System.out.println("  >> SPILL TO DISK detected");
        }

        // Keyset vs offset at 500k single batch
        long a0 = System.nanoTime();
        jdbc.queryForList("SELECT * FROM discrepancy_records WHERE ingestion_batch_id = " + batchIds.get(0) + " ORDER BY id LIMIT 50 OFFSET 50000");
        System.out.println("\nOFFSET 50000 time: " + (System.nanoTime()-a0)/1_000_000 + " ms");
        long k0 = System.nanoTime();
        // keyset: find lastId at offset 50000
        Long lastId = jdbc.queryForObject("SELECT id FROM discrepancy_records WHERE ingestion_batch_id = " + batchIds.get(0) + " ORDER BY id LIMIT 1 OFFSET 50000", Long.class);
        jdbc.queryForList("SELECT * FROM discrepancy_records WHERE ingestion_batch_id = " + batchIds.get(0) + " AND id > " + lastId + " ORDER BY id LIMIT 50");
        System.out.println("KEYSET after id " + lastId + " time: " + (System.nanoTime()-k0)/1_000_000 + " ms");

        // CSV keyset streaming count verification (100k batch slice)
        long csvStart = System.nanoTime();
        long lastId2 = 0; long cnt=0;
        while (true) {
            List<Long> ids = jdbc.queryForList("SELECT id FROM discrepancy_records WHERE ingestion_batch_id = " + batchIds.get(0) + " AND id > " + lastId2 + " ORDER BY id LIMIT 1000", Long.class);
            if (ids.isEmpty()) break;
            cnt += ids.size();
            lastId2 = ids.get(ids.size()-1);
            if (ids.size()<1000) break;
        }
        System.out.println("KEYSET full scan count for batch " + batchIds.get(0) + " = " + cnt + " in " + (System.nanoTime()-csvStart)/1_000_000 + " ms (no dup, no missing if cnt==100000)");
        Assertions.assertEquals(100000, cnt);

        // Now test 1M by inserting another 500k (total 1M)
        System.out.println("\n=== Extending to 1M ===");
        long t1 = System.nanoTime();
        for (Long bid : batchIds) {
            String sql2 = """
                INSERT INTO discrepancy_records (alert_id, tsp, discrepancy_type, detection_time, state, status, ingestion_batch_id)
                SELECT 'ALERT-' || (200000 + (g % 5000)), 'Airtel', 'COMPLETE_FAILURE', NOW() - ((g % 1000) || ' minutes')::interval, 'State-1', 'OPEN', %d FROM generate_series(1,100000) g
                """.formatted(bid);
            jdbc.execute(sql2);
        }
        System.out.println("Additional 500k INSERT in " + (System.nanoTime()-t1)/1_000_000 + " ms");
        long total2 = jdbc.queryForObject("SELECT COUNT(*) FROM discrepancy_records", Long.class);
        System.out.println("TOTAL now 1M = " + total2);
        jdbc.execute("ANALYZE discrepancy_records");
        // Explain at 1M
        List<String> plan1M = jdbc.query("EXPLAIN (ANALYZE, BUFFERS) SELECT tsp, COUNT(*) FROM discrepancy_records WHERE ingestion_batch_id = " + batchIds.get(0) + " GROUP BY tsp", (rs,i)->rs.getString(1));
        System.out.println("\n1M GROUP BY tsp:");
        plan1M.forEach(l->System.out.println("  "+l));
    }
}
