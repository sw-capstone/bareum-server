CREATE TABLE analysis_dispatch (
    analysis_id BIGINT PRIMARY KEY REFERENCES report_analysis(id) ON DELETE CASCADE,
    next_action VARCHAR(20) NOT NULL DEFAULT 'SUBMIT'
        CHECK (next_action IN ('SUBMIT', 'CHECK_PROGRESS')),
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_analysis_dispatch_due ON analysis_dispatch (next_attempt_at, analysis_id);

-- 시작 API가 먼저 접수한 분석을 이어받되, 이미 실행 중인 분석은 상태만 확인한다.
INSERT INTO analysis_dispatch (analysis_id, next_action)
SELECT a.id, CASE WHEN a.status = 'PENDING' THEN 'SUBMIT' ELSE 'CHECK_PROGRESS' END
FROM report_analysis a
JOIN report_content c ON c.id = a.content_id
JOIN report r ON r.id = c.report_id
WHERE a.status IN ('PENDING', 'PROCESSING') AND a.deleted_at IS NULL
    AND r.deleted_at IS NULL AND r.intake_cancelled_at IS NULL;
