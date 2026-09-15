-- V3 — Scalability: composite indexes for common query patterns + report_jobs table

-- Composite indexes on discrepancy_records for production filters
-- These support pagination + filtering without full table scans
CREATE INDEX IF NOT EXISTS idx_disc_batch_tsp ON public.discrepancy_records(ingestion_batch_id, tsp);
CREATE INDEX IF NOT EXISTS idx_disc_batch_type ON public.discrepancy_records(ingestion_batch_id, discrepancy_type);
CREATE INDEX IF NOT EXISTS idx_disc_batch_time ON public.discrepancy_records(ingestion_batch_id, detection_time);
CREATE INDEX IF NOT EXISTS idx_disc_batch_tsp_time ON public.discrepancy_records(ingestion_batch_id, tsp, detection_time);
CREATE INDEX IF NOT EXISTS idx_disc_batch_tsp_type ON public.discrepancy_records(ingestion_batch_id, tsp, discrepancy_type);
CREATE INDEX IF NOT EXISTS idx_disc_alert_tsp ON public.discrepancy_records(alert_id, tsp);
CREATE INDEX IF NOT EXISTS idx_disc_batch_status ON public.discrepancy_records(ingestion_batch_id, status);

-- Report jobs for async background generation — do not block HTTP
CREATE TABLE IF NOT EXISTS public.report_jobs (
    id              bigserial PRIMARY KEY,
    batch_id        bigint NOT NULL REFERENCES public.ingestion_batches(id),
    date_from       timestamp without time zone,
    date_to         timestamp without time zone,
    tsp_filter      varchar(200),
    status          varchar(20) NOT NULL DEFAULT 'QUEUED',
    progress_pct    integer DEFAULT 0,
    generated_by    varchar(200),
    created_at      timestamp without time zone NOT NULL DEFAULT now(),
    started_at      timestamp without time zone,
    completed_at    timestamp without time zone,
    file_name       varchar(500),
    file_size_bytes bigint,
    file_path       varchar(500),
    error_message   text,
    total_records   bigint
);
CREATE INDEX IF NOT EXISTS idx_rj_status ON public.report_jobs(status);
CREATE INDEX IF NOT EXISTS idx_rj_batch ON public.report_jobs(batch_id);
CREATE INDEX IF NOT EXISTS idx_rj_created ON public.report_jobs(created_at DESC);

-- Additional index for top-alerts aggregation
CREATE INDEX IF NOT EXISTS idx_disc_batch_alert ON public.discrepancy_records(ingestion_batch_id, alert_id);
