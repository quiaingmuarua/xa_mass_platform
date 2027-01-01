SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- Display-only edits must not advance the revision used for Key authorization.
ALTER TABLE llm.settings ADD COLUMN IF NOT EXISTS profile_revision bigint NOT NULL DEFAULT 0;
ALTER TABLE llm.actual_models ADD COLUMN IF NOT EXISTS profile jsonb;

UPDATE platform.deployment SET minimum_runtime_contract=15 WHERE minimum_runtime_contract<15;
