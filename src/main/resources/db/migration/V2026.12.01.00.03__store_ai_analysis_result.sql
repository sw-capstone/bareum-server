ALTER TABLE report_analysis
    ADD COLUMN ai_finished_at TIMESTAMPTZ,
    ADD COLUMN ai_issue_groups JSONB CHECK (jsonb_typeof(ai_issue_groups) = 'array');

CREATE INDEX idx_analysis_report_generation_pending ON report_analysis_step (id)
    WHERE step_code = 'REPORT_GENERATION' AND status = 'PROCESSING';
