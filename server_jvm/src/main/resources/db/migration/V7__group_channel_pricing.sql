SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- user_groups has at most 128 entries. IDs may be reused after deletion.
ALTER TABLE llm.user_groups ADD COLUMN IF NOT EXISTS group_identity uuid;
UPDATE llm.user_groups SET group_identity = gen_random_uuid() WHERE group_identity IS NULL;
ALTER TABLE llm.group_channels
    ADD COLUMN IF NOT EXISTS multiplier_units bigint NOT NULL DEFAULT 10000
    CHECK (multiplier_units BETWEEN 0 AND 1000000);

-- No update or FK to live policy. NULL consumption_pricing means pre-V7.
-- USD units are 10^-12 for amount and 10^-16 for consumption_amount.
ALTER TABLE llm.usage_calls
    ADD COLUMN IF NOT EXISTS group_identity uuid,
    ADD COLUMN IF NOT EXISTS group_id text,
    ADD COLUMN IF NOT EXISTS group_name text,
    ADD COLUMN IF NOT EXISTS multiplier_units bigint,
    ADD COLUMN IF NOT EXISTS consumption_pricing text,
    ADD COLUMN IF NOT EXISTS consumption_amount numeric(25,0);

-- Contract 1 replaces grants without preserving their multipliers.
UPDATE platform.deployment SET minimum_runtime_contract = 2 WHERE minimum_runtime_contract < 2;
