CREATE TABLE analysis_request (
    request_key UUID PRIMARY KEY,
    retry_source_id BIGINT REFERENCES report_analysis(id) ON DELETE CASCADE,
    analysis_id BIGINT NOT NULL REFERENCES report_analysis(id) ON DELETE CASCADE
);

INSERT INTO analysis_request (request_key, analysis_id)
SELECT request_key, id FROM report_analysis;

CREATE INDEX ix_analysis_request_result ON analysis_request (analysis_id);
CREATE INDEX ix_analysis_request_source ON analysis_request (retry_source_id) WHERE retry_source_id IS NOT NULL;

-- 자동 재시도 횟수와 별도로 사용자 요청을 식별해 이전 생성 작업의 뒤늦은 처리를 막는다.
ALTER TABLE report_analysis_step ADD COLUMN generation_request_key UUID;
