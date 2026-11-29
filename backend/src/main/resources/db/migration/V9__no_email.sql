-- CR-008: SmartCart sends no email. The account is recovered with the full name and email given at sign-up;
-- exports are downloaded in the app.

ALTER TABLE users ADD COLUMN full_name TEXT NOT NULL DEFAULT '';
ALTER TABLE users DROP COLUMN email_verified;

DROP TABLE email_verifications;   -- CR-003 §2 codes
DROP TABLE recovery_challenges;   -- emailed reset codes
DROP TABLE email_outbox;          -- the development mail outbox

-- One live recovery token per account: random, single use, 10 minutes; only a keyed hash is kept.
CREATE TABLE recovery_tokens (
    user_id    TEXT        PRIMARY KEY REFERENCES users(user_id) ON DELETE CASCADE,
    token_hash TEXT        NOT NULL UNIQUE,
    created_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    used_at    TIMESTAMPTZ
);

-- A prepared export, downloadable in the app for 7 days.
CREATE TABLE data_exports (
    request_id TEXT        PRIMARY KEY,
    user_id    TEXT        NOT NULL REFERENCES users(user_id) ON DELETE CASCADE,
    ready_at   TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    body       JSON        NOT NULL
);
CREATE INDEX data_exports_user ON data_exports (user_id);
