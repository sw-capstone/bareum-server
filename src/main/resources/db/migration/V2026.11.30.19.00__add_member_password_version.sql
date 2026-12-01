ALTER TABLE member
    ADD COLUMN password_version BIGINT NOT NULL DEFAULT 0
    CHECK (password_version >= 0);
