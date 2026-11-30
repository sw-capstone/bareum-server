ALTER TABLE analysis_dispatch
    DROP CONSTRAINT analysis_dispatch_next_action_check,
    ADD CONSTRAINT ck_analysis_dispatch_action
        CHECK (next_action IN ('SUBMIT', 'CHECK_ACCEPTANCE', 'CHECK_PROGRESS', 'REVIEW_REQUIRED')),
    ADD COLUMN attempt_count INTEGER NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    ADD COLUMN lease_token UUID,
    ADD COLUMN last_error VARCHAR(64);

CREATE INDEX idx_analysis_dispatch_submit_due ON analysis_dispatch (next_attempt_at, analysis_id)
    WHERE next_action IN ('SUBMIT', 'CHECK_ACCEPTANCE');
