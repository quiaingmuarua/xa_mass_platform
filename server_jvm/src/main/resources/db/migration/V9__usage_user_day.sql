SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- Rebuildable application projections. No backfill or rewrite of the ledger during DDL.
CREATE TABLE IF NOT EXISTS llm.usage_user_day (
    report_day date NOT NULL, user_id text NOT NULL,
    requests bigint NOT NULL, completed bigint NOT NULL, failures bigint NOT NULL, interruptions bigint NOT NULL,
    last_call bigint NOT NULL,
    tokens numeric, dollars numeric, consumption numeric,
    priced bigint NOT NULL, estimated bigint NOT NULL, incomplete bigint NOT NULL, unpriced bigint NOT NULL,
    estimates numeric, failed_usd numeric, failed_valued bigint NOT NULL,
    valued bigint NOT NULL, estimated_amount numeric, actual_estimated bigint NOT NULL,
    free bigint NOT NULL, actual_unpriced bigint NOT NULL, actual_incomplete bigint NOT NULL,
    legacy bigint NOT NULL, failed_amount numeric, failed_actual bigint NOT NULL,
    cache_samples bigint NOT NULL, reads numeric, inputs numeric,
    failed_tokens numeric, failed_samples bigint NOT NULL,
    input numeric, input_samples bigint NOT NULL, input_value numeric, actual_input_value numeric,
    output numeric, output_samples bigint NOT NULL, output_value numeric, actual_output_value numeric,
    cache_read numeric, cache_read_samples bigint NOT NULL, read_value numeric, actual_read_value numeric,
    cache_write numeric, cache_write_samples bigint NOT NULL, write_value numeric, actual_write_value numeric,
    -- Global date ranges and per-customer reconciliation use opposite leading keys.
    PRIMARY KEY(report_day,user_id),
    CONSTRAINT usage_user_day_by_user UNIQUE(user_id,report_day)
) WITH (fillfactor = 80);

-- NULL applied means that the initial (finished,seq) scan has not been published.
CREATE TABLE IF NOT EXISTS llm.usage_rollup_state (
    singleton boolean PRIMARY KEY DEFAULT true CHECK(singleton),
    zone text NOT NULL, format bigint NOT NULL,
    base_high bigint NOT NULL, scan_time bigint NOT NULL, scan_seq bigint NOT NULL,
    applied bigint, updated bigint
);
