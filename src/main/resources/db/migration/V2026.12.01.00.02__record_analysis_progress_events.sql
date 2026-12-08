ALTER TABLE report_analysis
    ADD COLUMN progress_version BIGINT NOT NULL DEFAULT 0;

CREATE TABLE analysis_progress_event (
    analysis_id BIGINT NOT NULL REFERENCES report_analysis(id) ON DELETE CASCADE,
    event_id UUID NOT NULL,
    PRIMARY KEY (analysis_id, event_id)
);
