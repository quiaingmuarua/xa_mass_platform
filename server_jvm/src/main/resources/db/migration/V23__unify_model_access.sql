SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- Offline cutover only. Contract 16 fences all old writers in this transaction.
-- Existing grants, actual IDs, aliases, profiles and price evidence stay intact.
-- squawk-ignore ban-drop-column
ALTER TABLE llm.actual_models DROP COLUMN IF EXISTS coding_only;
UPDATE platform.deployment SET minimum_runtime_contract=16 WHERE minimum_runtime_contract<16;
