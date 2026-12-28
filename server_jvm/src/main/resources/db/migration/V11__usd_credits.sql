SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- Credits are exact integer units of 10^-16 USD. Existing point receipts stay separate.
CREATE TABLE IF NOT EXISTS platform.credit_accounts (
    user_id text PRIMARY KEY REFERENCES platform.users(user_id),
    balance numeric(38,0) NOT NULL,
    updated_at bigint NOT NULL
);
CREATE TABLE IF NOT EXISTS platform.credit_adjustments (
    request_id uuid PRIMARY KEY,
    user_id text NOT NULL REFERENCES platform.users(user_id),
    actor text NOT NULL,
    kind text NOT NULL,
    delta numeric(38,0) NOT NULL,
    reason text NOT NULL,
    reference text NOT NULL,
    balance_before numeric(38,0) NOT NULL,
    balance_after numeric(38,0) NOT NULL,
    applied boolean NOT NULL,
    created_at bigint NOT NULL
);
CREATE INDEX IF NOT EXISTS credit_adjustment_user ON platform.credit_adjustments(user_id,created_at DESC,request_id DESC);

ALTER TABLE llm.user_groups ADD COLUMN IF NOT EXISTS charge_credits boolean NOT NULL DEFAULT false;
ALTER TABLE llm.user_groups ADD COLUMN IF NOT EXISTS user_concurrency integer NOT NULL DEFAULT 4;
ALTER TABLE llm.usage_calls ADD COLUMN IF NOT EXISTS charge_credits boolean;
ALTER TABLE llm.usage_calls ADD COLUMN IF NOT EXISTS debit_status text;
ALTER TABLE llm.usage_calls ADD COLUMN IF NOT EXISTS debited numeric(25,0);
ALTER TABLE llm.usage_user_day ADD COLUMN IF NOT EXISTS debited numeric;
ALTER TABLE llm.usage_user_day ADD COLUMN IF NOT EXISTS debit_count bigint;
GRANT SELECT,INSERT,UPDATE ON platform.credit_accounts TO xa_mass_runtime;
GRANT SELECT,INSERT ON platform.credit_adjustments TO xa_mass_runtime;
UPDATE platform.deployment SET minimum_runtime_contract=5 WHERE minimum_runtime_contract<5;
