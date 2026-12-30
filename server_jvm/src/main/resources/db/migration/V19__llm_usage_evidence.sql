SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- Old calls keep the amounts and evidence they actually recorded. No ledger backfill.
ALTER TABLE llm.usage_calls
    ADD COLUMN IF NOT EXISTS final_output boolean,
    ADD COLUMN IF NOT EXISTS pricing_reason text,
    ADD COLUMN IF NOT EXISTS conditional_price boolean;

-- The new projection format is rebuilt in bounded transactions by the Usage consumer.
ALTER TABLE llm.usage_user_day
    ADD COLUMN IF NOT EXISTS first_start bigint,
    ADD COLUMN IF NOT EXISTS last_seq bigint,
    ADD COLUMN IF NOT EXISTS exact_value numeric,
    ADD COLUMN IF NOT EXISTS observed_only bigint,
    ADD COLUMN IF NOT EXISTS unbillable bigint,
    ADD COLUMN IF NOT EXISTS missing_final bigint,
    ADD COLUMN IF NOT EXISTS legacy_meter bigint,
    ADD COLUMN IF NOT EXISTS legacy_value numeric,
    ADD COLUMN IF NOT EXISTS legacy_debit bigint,
    ADD COLUMN IF NOT EXISTS conditional_count bigint,
    ADD COLUMN IF NOT EXISTS unattributed bigint,
    ADD COLUMN IF NOT EXISTS refused bigint,
    ADD COLUMN IF NOT EXISTS anomalies bigint,
    ADD COLUMN IF NOT EXISTS example_seq bigint;
-- Instances retain only the additive business measures. Percentiles, Key-level
-- breakdowns and model analysis stay with the existing raw/user projections.
CREATE TABLE IF NOT EXISTS llm.usage_instance_day (
    report_day date NOT NULL, host text, instance text,
    requests bigint NOT NULL, completed bigint NOT NULL, failures bigint NOT NULL, interruptions bigint NOT NULL,
    refused bigint NOT NULL, tokens numeric, input numeric, input_samples bigint NOT NULL,
    output numeric, output_samples bigint NOT NULL, cache_read numeric, cache_read_samples bigint NOT NULL,
    cache_write numeric, cache_write_samples bigint NOT NULL,
    priced bigint NOT NULL, estimated bigint NOT NULL, unpriced bigint NOT NULL, incomplete bigint NOT NULL,
    missing_final bigint NOT NULL, dollars numeric, exact_value numeric, estimates numeric,
    consumption numeric, valued bigint NOT NULL, free bigint NOT NULL, legacy bigint NOT NULL,
    observed_only bigint NOT NULL, unbillable bigint NOT NULL, debited numeric, debit_count bigint NOT NULL,
    legacy_debit bigint NOT NULL, legacy_meter bigint NOT NULL, legacy_value numeric, conditional_count bigint NOT NULL,
    unattributed bigint NOT NULL, anomalies bigint NOT NULL, failed_tokens numeric, failed_samples bigint NOT NULL,
    failed_usd numeric, failed_amount numeric, failed_valued bigint NOT NULL, failed_actual bigint NOT NULL,
    first_start bigint NOT NULL, last_seq bigint NOT NULL, example_seq bigint,
    CHECK ((host IS NULL) = (instance IS NULL)),
    UNIQUE NULLS NOT DISTINCT (report_day,host,instance)
) WITH (fillfactor=80);

-- A non-null date is the earliest completely published report day. NULL after backfill.
ALTER TABLE llm.usage_rollup_state ADD COLUMN IF NOT EXISTS covered_from date;

-- Older writers lose final-output evidence. Older consumers can destroy the new checkpoint.
UPDATE platform.deployment SET minimum_runtime_contract=12 WHERE minimum_runtime_contract<12;
GRANT SELECT,INSERT,UPDATE,DELETE ON llm.usage_instance_day TO xa_mass_runtime;
