ALTER TABLE email_verification_outbox DROP CONSTRAINT email_verification_outbox_purpose_check;
ALTER TABLE email_verification_outbox ADD CONSTRAINT email_verification_outbox_purpose_check
    CHECK (purpose IN ('SIGNUP', 'PASSWORD_RESET', 'ACCOUNT_WITHDRAWAL'));

-- 파일 파기가 끝나기 전에 회원 행을 제거하지 않는다. 파기 완료 후 이 작업도 함께 제거한다.
CREATE TABLE member_erasure (
    member_id BIGINT PRIMARY KEY REFERENCES member(id) ON DELETE CASCADE,
    requested_at TIMESTAMPTZ NOT NULL
);