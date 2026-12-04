ALTER TABLE report_intake_request ADD COLUMN reserved_filename VARCHAR(255);

CREATE UNIQUE INDEX uk_intake_processing_filename
    ON report_intake_request (member_id, reserved_filename)
    WHERE status = 'PROCESSING' AND reserved_filename IS NOT NULL;

-- 기존 성공 응답도 재전송 시 원본 파일의 저장된 이름을 반환한다.
UPDATE report_intake_request i
SET response_body = jsonb_set(i.response_body, '{filename}', to_jsonb(f.filename))
FROM report_file f
WHERE i.report_id = f.report_id AND f.file_role = 'ORIGINAL' AND i.status = 'SUCCEEDED';
