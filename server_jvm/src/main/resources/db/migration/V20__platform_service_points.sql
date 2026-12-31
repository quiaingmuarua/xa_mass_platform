SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- Preview balances, unit prices and debits keep their exact stored values. A price
-- unit is one service point. Only new references carry source-currency evidence.
ALTER TABLE llm.usage_calls ADD COLUMN IF NOT EXISTS price_currency text;

-- Preserve V19's USD reference measures exclusively for pre-cutover facts.
-- Standard amounts stay at scale 12. Consumption and debits remain at scale 16.
ALTER TABLE llm.usage_user_day
    ADD COLUMN IF NOT EXISTS service_points numeric,
    ADD COLUMN IF NOT EXISTS exact_points numeric,
    ADD COLUMN IF NOT EXISTS estimated_points numeric,
    ADD COLUMN IF NOT EXISTS failed_points numeric,
    ADD COLUMN IF NOT EXISTS input_points numeric,
    ADD COLUMN IF NOT EXISTS output_points numeric,
    ADD COLUMN IF NOT EXISTS read_points numeric,
    ADD COLUMN IF NOT EXISTS write_points numeric;
ALTER TABLE llm.usage_instance_day
    ADD COLUMN IF NOT EXISTS service_points numeric,
    ADD COLUMN IF NOT EXISTS exact_points numeric,
    ADD COLUMN IF NOT EXISTS estimated_points numeric,
    ADD COLUMN IF NOT EXISTS failed_points numeric;

UPDATE platform.deployment SET minimum_runtime_contract=13 WHERE minimum_runtime_contract<13;
