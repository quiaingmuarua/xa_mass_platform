SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- Adjustments and task debits have distinct idempotency domains.
CREATE TABLE IF NOT EXISTS batch_checks.task_charges (
    ledger_id uuid PRIMARY KEY,
    task_id text NOT NULL,
    request_id uuid NOT NULL,
    user_id text NOT NULL REFERENCES platform.users(user_id),
    actor text NOT NULL,
    check_id text NOT NULL,
    unit_usd numeric(22,6) NOT NULL CHECK (unit_usd>0),
    quantity bigint NOT NULL CHECK (quantity>0),
    amount numeric(38,0) NOT NULL CHECK (amount>0),
    sequence bigint GENERATED ALWAYS AS IDENTITY UNIQUE,
    balance_before numeric(38,0) NOT NULL,
    balance_after numeric(38,0) NOT NULL,
    charged_task text UNIQUE,
    created_at bigint NOT NULL,
    CHECK (charged_task IS NULL OR charged_task=task_id),
    UNIQUE (task_id,request_id)
);

-- Unconverted point evidence, accessible only to the stopped deployment's migration tooling.
CREATE TABLE IF NOT EXISTS platform.legacy_points (
    user_id text NOT NULL,
    field_name text NOT NULL,
    original_value text NOT NULL,
    PRIMARY KEY(user_id,field_name)
);

CREATE TABLE IF NOT EXISTS batch_checks.legacy_configuration (
    singleton boolean PRIMARY KEY DEFAULT true CHECK(singleton),
    document text NOT NULL,
    fingerprint text NOT NULL
);

UPDATE platform.deployment SET minimum_runtime_contract=6 WHERE minimum_runtime_contract<6;
