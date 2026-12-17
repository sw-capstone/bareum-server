CREATE TABLE google_withdrawal_nonce (
    member_id BIGINT PRIMARY KEY REFERENCES member(id) ON DELETE CASCADE,
    nonce_hash CHAR(64) NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL
);
