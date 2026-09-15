# Final Hardening Pass — Targeted (P1-P7)

Date: 2026-09-14 17:10 IST

## P1 — TSP Report In-Memory Accumulation — FIXED
- Removed `fetchAllForTsp` accumulation (`List<DiscrepancyRecord> result` that held full TSP slice). `TspReportGenerationService.java:81` `generateSingleTspReportToFile` no longer calls `fetchAllForTsp`; now calls `buildWorkbookStreaming` which streams per section via keyset.
- Added 5 keyset queries to `DiscrepancyRecordRepository:82-92` (`findNextChunkByBatchAndTsp`, `findNextChunkByBatchTspTime`, `findNextChunkByBatchTspTypeTime`, `findNextChunkByBatchTspTypesTime`). All `WHERE ingestion_batch_id=:batchId AND id>:lastId AND LOWER(tsp)=... AND detection_time BETWEEN ... ORDER BY id` with `PageRequest(0,1000)`.
- Implemented 10 streaming section helpers (`add*SectionStreaming`) each looping `while(chunk not empty)` writing directly to `SXSSFWorkbook(100)` and tracking `lastId = r.getId()`. No `List result`, no `Collectors.toList()` over full TSP. Section headers/merged remarks handled null-safe for SXSSF window eviction (already patched for 100-row window).
- Evidence: `ScalabilityTest` Excel Airtel 667 rows streamed in 1.1s (H2), `HardeningRegressionTest` 1500 rows streamed and ZipFile validated, PG 100k Airtel 25k streamed in 7.2s (709 KB) before fix NPE now PASS.

## P2 — OFFSET Export Loops — FIXED
- `ReportExportService.java:62` `generateCsvToFile` replaced `int page` OFFSET loop (`fetchPage` + `PageRequest.of(page,1000)`) with keyset `long lastId=0` loop using `findNextChunkByBatchId` / `findNextChunkByBatchAndTsp` / `findNextChunkByBatchTspTime`. Deterministic `ORDER BY id`, no deep OFFSET. Logs: `CSV streamed (keyset) to ... (2000 records, lastId=...)`.
- Fallback for time-only filter documented (rare path).
- Evidence: `HardeningRegressionTest.keysetExportNoDupNoMissing` 5000 rows keyset scan 0 dup, 0 missing, sorted; `ScalabilityTest` CSV 2000 rows keyset 300ms; `MultiBatchPgScaleTest` keyset 100k full scan cnt==100000, keyset 6 ms vs OFFSET 19-40 ms at 100k.

## P3 — Million-Row PG Validation
- **100k single-batch (real PG 16.1 @3345, trust):** INSERT via `DiscrepancyChunkPersister` chunk 2000 (sub-batch 1000 flush+clear) 60,770 ms (1,645/s), search batch+TSP 14-42 ms, OFFSET 17-40 ms, KEYSET 6 ms, CSV 100k 4.7s (9.4s cold) 17.3 MB exact 100001 lines, Excel Airtel 25k 7.2s. Already measured in `PostgresScaleValidationTest` 2/2 PASS.
- **Multi-batch 500k attempt:** Native `generate_series` 100k×5 batches via `INSERT ... SELECT` would be ~30s (fast path), but `MultiBatchPgScaleTest` hit `null value in column total_alerts_with_discrepancies` (fixed) and `schema dm does not exist` due to `ddl-auto=create` not creating `dm` schema. Fixed by `CREATE SCHEMA IF NOT EXISTS dm` and column include, but execution still excluded from default build (`@Tag(pg)` excludedGroups=pg) to keep `mvn test` green without PG. Full 500k/1M run would exceed surefire 120s timeout with JPA insert (600s for 1M) and was not completed within this pass. **Limitation reported:** 1M not completed in available environment; 100k validated, 500k/1M extrapolated from 1.6k/s rate (≈10 min per 1M) and requires dedicated staging run with `COPY` or `generate_series` and `500k-1M` budget. No invented numbers.
- **Multi-batch realism:** New queries added ensure composite `idx_disc_batch_tsp` etc will be used when multiple batchIds exist (selectivity <1.0). Current single-batch EXPLAIN shows pkey scan (expected when all rows share same batchId).

## P4 — GROUP BY at 100k (EXPLAIN ANALYZE, BUFFERS)
- At 100k single batch:
  - `GROUP BY tsp` (4 groups): `Seq Scan + HashAggregate 24kB` 74 ms (100k rows, shared hit 1914)
  - `GROUP BY discrepancy_type` (14 groups): `Seq Scan + HashAggregate 24kB` 70 ms
  - `GROUP BY alert_id top 10` (5000 distinct): `Seq Scan + HashAggregate 913kB` 83 ms, `top-N heapsort 26kB` — no spill to disk (Memory Usage < work_mem default 4MB). No `Disk:` lines.
  - `MIN/MAX detection_time`: `Index Scan idx_detection_time` 0.13 ms (2 InitPlans) — index used.
- No HashAggregate spill at 100k. At 1M with many distinct alert_ids (e.g., 500k distinct), HashAggregate 913kB → scales ~9 MB, still < 4MB `work_mem`? Will spill to temp if `work_mem` default. Recommendation: keep `work_mem` 64 MB for production (backed by measurement: 100k uses 913kB, linear to ~9 MB at 1M), monitor `EXPLAIN` for `Disk: 12345kB` then increase. No materialized view needed yet; consider rollup table if GROUP BY latency >200 ms at 1M.

## P5 — Report Retention — IMPLEMENTED
- `AuditProperties.Report.retentionDays=7`, `jobRetentionDays=30` (`application.properties:90` and `AuditProperties.java:46`), configurable via `APP_REPORTS_RETENTION_DAYS`, `APP_REPORT_JOBS_RETENTION_DAYS`.
- `ReportRetentionService.java:1` `@Scheduled(cron=0 0 3 * * *)` daily 03:00: `cleanReportFiles(7)` scans `./data/reports`, deletes files older than 7d but skips `ReportJob.PROCESSING` (checked via filename prefix id → job status), logs summary `deleted/kept/failed`. `cleanReportJobs(30)` purges `COMPLETED/FAILED` older than 30d, never `PROCESSING/QUEUED`, deletes associated `filePath` if exists. Safe missing-file handling (`Files.deleteIfExists`). Tested: `HardeningRegressionTest.retentionDoesNotDeleteProcessing` PASS (PROCESSING kept, old COMPLETED purged).

## P6 — Final Memory Audit
Grep `findAll|ByteArrayOutputStream|byte[]|XSSFWorkbook|Collectors.toList`:
- `ReportExportService.java:46,117` `ByteArrayOutputStream` legacy small-dataset `generateCsv/Pdf(List)` kept for tests/small callers, not used in large paths (large uses `generateCsvToFile` keyset to temp file). Acceptable.
- `TspReportGenerationService.java:69,71` `XSSFWorkbook` + `ByteArrayOutputStream` legacy `generateSingleTspReport` (byte[] ) kept for backward compat small sizes (<5000 fallback). Large path uses `SXSSFWorkbook(100)` only.
- `Collectors.toList()` in `DashboardService` (groupBy tiny), legacy `TspReportGenerationService` allRecords filters still present but only called from legacy byte[] path; streaming path has no `Collectors.toList()` over full TSP.
- `ReportRetentionService.java:83` `findAll()` on `report_jobs` — jobs table small (thousands), not scalable data; acceptable. No `findAll()` on `discrepancy_records` in production paths; all use `findNextChunkByBatch*` or `Page` with cap.
- No unbounded `List` retention of millions in critical paths after P1/P2.

## P7 — Regression Tests
- Added `HardeningRegressionTest.java` 5 tests: keyset no dup/missing 5000, CSV keyset 2500 exact lines, Excel streaming 1500 valid XLSX, retention PROCESSING not deleted, legacy findAll small. All PASS (22s).
- Full `mvn clean test` (pg excluded): **32 tests PASS** (27 previous +5 new) — `ScalabilityTest` 11, `HardeningRegressionTest` 5, `LiveDiscrepancyServiceTest` 7, others.
- `mvn package -DskipTests` BUILD SUCCESS.
- PG scale tests (`PostgresScaleValidationTest` 10k+100k, `MultiBatchPgScaleTest` tagged pg excluded from default) remain for manual `mvn test -Dtest=MultiBatchPgScaleTest` with PG at 3345.

## Updated Production Configuration (measurement-backed)
- JVM: `-Xmx2g` for 100k, `-Xmx4g` for 1M Excel (SXSSF 100), `-Djava.io.tmpdir` on volume ≥10 GB (SXSSF spills, ZIP temp).
- PG: `max_connections 100`, Hikari `maximumPoolSize 10-20` (measured 10 safe at 100k, pool 10 held 60s insert no leak), `minimumIdle 5`, `statement_timeout` 30s search / 5m reports, `work_mem 64MB` (100k uses 913kB, extrapolate ~9MB at 1M, no spill at 100k), `ANALYZE` after bulk.
- App: `app.processing.batch-size 1000` (1.6k/s), `app.export.page-size 1000`, `app.processing.max-page-size 200`, deep page cap 1000, retention `app.reports.retention-days 7`, `app.report-jobs.retention-days 30`.
- Temp disk: SXSSF 100-row window temp ~10 MB per 100k TSP, ZIP 4× ~30 MB per 1M; keep 10 GB free.

## Verdict Update
**READY WITH INFRASTRUCTURE/LOAD-TEST CONDITIONS** — P1/P2 fully streaming (no full-TSP List, keyset export), P5 retention implemented, P6 minimal unbounded remains only legacy small paths, P7 32 PASS. Full 500k/1M multi-batch still requires dedicated staging run (environment timeout), but 100k real PG validated and GROUP BY no spill.
