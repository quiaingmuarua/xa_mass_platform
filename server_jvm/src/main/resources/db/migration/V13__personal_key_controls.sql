SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

ALTER TABLE llm.personal_keys ADD COLUMN IF NOT EXISTS enabled boolean NOT NULL DEFAULT true;
ALTER TABLE llm.personal_keys ADD COLUMN IF NOT EXISTS expires_at bigint;
ALTER TABLE llm.personal_keys ADD COLUMN IF NOT EXISTS daily_limit numeric(38,0);
ALTER TABLE llm.personal_keys ADD COLUMN IF NOT EXISTS total_limit numeric(38,0);
ALTER TABLE llm.personal_keys ADD COLUMN IF NOT EXISTS max_concurrency bigint;
ALTER TABLE llm.personal_keys ADD COLUMN IF NOT EXISTS secret_revision bigint NOT NULL DEFAULT 1;
ALTER TABLE llm.personal_keys ADD COLUMN IF NOT EXISTS secret_reset_at bigint;

-- Active-key admission state only. Revocation never cascades to usage or the wallet.
CREATE TABLE IF NOT EXISTS llm.key_spend (
    key_id text PRIMARY KEY REFERENCES llm.personal_keys(id) ON DELETE CASCADE,
    user_id text NOT NULL REFERENCES platform.users(user_id),
    tracking_since bigint NOT NULL DEFAULT (extract(epoch FROM statement_timestamp()) * 1000)::bigint,
    total_debited numeric(38,0) NOT NULL DEFAULT 0 CHECK (total_debited >= 0),
    reporting_day date,
    day_debited numeric(38,0) NOT NULL DEFAULT 0 CHECK (day_debited BETWEEN 0 AND total_debited),
    reporting_zone text,
    CHECK ((reporting_day IS NULL) = (reporting_zone IS NULL)),
    CHECK (reporting_day IS NOT NULL OR total_debited = 0)
);
INSERT INTO llm.key_spend(key_id,user_id) SELECT id,user_id FROM llm.personal_keys;
UPDATE platform.deployment SET minimum_runtime_contract=7 WHERE minimum_runtime_contract<7;
