SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- A missing legacy credential may be an explicit revocation.
ALTER TABLE platform.users ADD COLUMN IF NOT EXISTS enabled boolean NOT NULL DEFAULT false;
UPDATE platform.users SET enabled = true WHERE access_key_sha256 IS NOT NULL;

CREATE TABLE IF NOT EXISTS platform.external_identities (
    provider text NOT NULL CHECK (provider IN ('github', 'google')),
    subject text NOT NULL CHECK (length(subject) BETWEEN 1 AND 255),
    user_id text NOT NULL REFERENCES platform.users(user_id),
    linked_at bigint NOT NULL,
    display_label text NOT NULL,
    PRIMARY KEY (provider, subject),
    UNIQUE (user_id, provider)
);

UPDATE platform.deployment SET minimum_runtime_contract=8 WHERE minimum_runtime_contract<8;
