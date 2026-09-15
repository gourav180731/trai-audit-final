-- V4 — Deduplicate composite indexes: keep V3 idx_disc_* as source of truth, drop entity-duplicates
-- These were created by ddl-auto=update before the entity was slimmed to single-col indexes only.
DROP INDEX IF EXISTS public.idx_batch_tsp;
DROP INDEX IF EXISTS public.idx_batch_type;
DROP INDEX IF EXISTS public.idx_batch_time;
DROP INDEX IF EXISTS public.idx_batch_tsp_time;
DROP INDEX IF EXISTS public.idx_discrepancy_batch;

-- Ensure V3 composites exist (idempotent) — these are the validated ones used by EXPLAIN plans
CREATE INDEX IF NOT EXISTS idx_disc_batch_tsp ON public.discrepancy_records(ingestion_batch_id, tsp);
CREATE INDEX IF NOT EXISTS idx_disc_batch_type ON public.discrepancy_records(ingestion_batch_id, discrepancy_type);
CREATE INDEX IF NOT EXISTS idx_disc_batch_time ON public.discrepancy_records(ingestion_batch_id, detection_time);
CREATE INDEX IF NOT EXISTS idx_disc_batch_tsp_time ON public.discrepancy_records(ingestion_batch_id, tsp, detection_time);
CREATE INDEX IF NOT EXISTS idx_disc_batch_tsp_type ON public.discrepancy_records(ingestion_batch_id, tsp, discrepancy_type);
CREATE INDEX IF NOT EXISTS idx_disc_batch_alert ON public.discrepancy_records(ingestion_batch_id, alert_id);
