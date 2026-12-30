SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- Only writers that also advance the daily balances may use this database.
UPDATE platform.deployment SET minimum_runtime_contract=11 WHERE minimum_runtime_contract<11;

CREATE TABLE IF NOT EXISTS platform.credit_calendar (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    zone text NOT NULL,
    fixed_seconds bigint,
    started timestamptz NOT NULL,
    first_day date NOT NULL,
    usage_floor bigint NOT NULL
);
-- The first Runtime knows the effective reporting zone (including a standalone launch).
-- Startup of an already initialized site never needs to read past calls.
CREATE VIEW platform.credit_usage_limit AS
    SELECT coalesce(max(seq),0) AS high FROM llm.usage_calls;

ALTER TABLE platform.credit_accounts
    ADD COLUMN IF NOT EXISTS baseline numeric(38,0) NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS posting_day date,
    ADD COLUMN IF NOT EXISTS opening numeric(38,0) NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS incoming numeric NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS outgoing numeric NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS start_version bigint NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS version bigint NOT NULL DEFAULT 0;
UPDATE platform.credit_accounts SET baseline=balance,opening=balance WHERE balance<>0 AND posting_day IS NULL;

CREATE TABLE IF NOT EXISTS platform.credit_days (
    user_id text NOT NULL REFERENCES platform.credit_accounts(user_id),
    posting_day date NOT NULL,
    opening numeric(38,0) NOT NULL,
    incoming numeric NOT NULL CHECK (incoming>=0),
    outgoing numeric NOT NULL CHECK (outgoing>=0),
    closing numeric(38,0) NOT NULL,
    start_version bigint NOT NULL,
    version bigint NOT NULL CHECK (version>start_version),
    PRIMARY KEY (user_id,posting_day),
    UNIQUE (posting_day,user_id),
    CHECK (incoming+outgoing>0)
);

-- Use one server round trip. Acquire the whole ordered set before sampling the
-- wall clock, even if a lock spans midnight. No per-user procedure or trigger.
CREATE FUNCTION platform.post_credits(ids text[], deltas numeric[], site_zone text, fixed_seconds bigint, first_day date)
RETURNS TABLE (booked date, after_balance numeric, affected bigint)
LANGUAGE plpgsql AS $$
DECLARE
    stamp timestamptz;
    d date;
    locked_count bigint;
    last_day date;
    earliest date;
BEGIN
    FOR attempt IN 1..2 LOOP
        SELECT count(*),min(posting_day),max(posting_day)
        INTO locked_count,earliest,last_day FROM (
            SELECT posting_day FROM platform.credit_accounts
            WHERE user_id=ANY(ids) ORDER BY user_id FOR NO KEY UPDATE
        ) locked;
        EXIT WHEN locked_count=cardinality(ids);
        IF attempt=2 THEN RAISE EXCEPTION 'Incomplete wallet batch'; END IF;
        INSERT INTO platform.credit_accounts(user_id,balance,updated_at)
        SELECT id,0,0 FROM unnest(ids) AS req(id) ORDER BY id ON CONFLICT DO NOTHING;
    END LOOP;
    stamp := clock_timestamp();
    d := CASE WHEN fixed_seconds IS NULL THEN (stamp AT TIME ZONE site_zone)::date
              ELSE (stamp AT TIME ZONE make_interval(secs=>fixed_seconds))::date END;
    IF d<first_day OR d<last_day THEN
        RAISE EXCEPTION 'Wallet clock moved backwards';
    END IF;
    IF earliest<d THEN
        INSERT INTO platform.credit_days(user_id,posting_day,opening,incoming,outgoing,closing,start_version,version)
        SELECT user_id,posting_day,opening,incoming,outgoing,balance,start_version,version
        FROM platform.credit_accounts WHERE user_id=ANY(ids) AND posting_day<d;
    END IF;
    RETURN QUERY WITH changes AS (
        UPDATE platform.credit_accounts a SET
            posting_day=d, updated_at=floor(extract(epoch from stamp)*1000)::bigint,
            opening=CASE WHEN a.posting_day=d THEN a.opening ELSE a.balance END,
            incoming=CASE WHEN a.posting_day=d THEN a.incoming ELSE 0 END+greatest(v.delta,0),
            outgoing=CASE WHEN a.posting_day=d THEN a.outgoing ELSE 0 END+greatest(-v.delta,0),
            start_version=CASE WHEN a.posting_day=d THEN a.start_version ELSE a.version END,
            version=a.version+1, balance=a.balance+v.delta
        FROM unnest(ids,deltas) AS v(id,delta)
        WHERE a.user_id=v.id AND v.delta<>0
        RETURNING a.balance
    ) SELECT d,CASE WHEN count(*)=1 THEN min(balance) END,count(*) FROM changes;
END $$;

-- Existing receipts remain undated. The constraints apply to new writes only.
ALTER TABLE platform.credit_adjustments ADD COLUMN IF NOT EXISTS posting_day date;
DO $$ BEGIN
    IF NOT EXISTS (SELECT FROM pg_constraint WHERE conrelid='platform.credit_adjustments'::regclass AND conname='adjustment_day') THEN
        ALTER TABLE platform.credit_adjustments ADD CONSTRAINT adjustment_day CHECK (applied=(posting_day IS NOT NULL)) NOT VALID;
    END IF;
END $$;
ALTER TABLE batch_checks.task_charges ADD COLUMN IF NOT EXISTS posting_day date;
DO $$ BEGIN
    IF NOT EXISTS (SELECT FROM pg_constraint WHERE conrelid='batch_checks.task_charges'::regclass AND conname='purchase_day') THEN
        ALTER TABLE batch_checks.task_charges ADD CONSTRAINT purchase_day CHECK ((charged_task IS NOT NULL)=(posting_day IS NOT NULL)) NOT VALID;
    END IF;
END $$;
ALTER TABLE llm.invitation_enrollments ADD COLUMN IF NOT EXISTS posting_day date;
DO $$ BEGIN
    IF NOT EXISTS (SELECT FROM pg_constraint WHERE conrelid='llm.invitation_enrollments'::regclass AND conname='gift_day') THEN
        ALTER TABLE llm.invitation_enrollments ADD CONSTRAINT gift_day CHECK ((gift>0)=(posting_day IS NOT NULL)) NOT VALID;
    END IF;
END $$;

-- Immutable boundaries belong to the serialized Usage writer. Only projections
-- and their independent checkpoint below may be discarded and rebuilt.
CREATE TABLE IF NOT EXISTS llm.credit_dates (
    posting_day date PRIMARY KEY,
    first_seq bigint NOT NULL UNIQUE REFERENCES llm.usage_calls(seq)
);
CREATE TABLE IF NOT EXISTS llm.credit_totals (
    posting_day date NOT NULL,
    user_id text NOT NULL,
    finished_day date NOT NULL,
    debited numeric NOT NULL,
    calls bigint NOT NULL,
    PRIMARY KEY (user_id,posting_day,finished_day)
);
CREATE TABLE IF NOT EXISTS llm.credit_progress (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    applied bigint NOT NULL
);

-- Read-only financial projections stay available when the application is disabled.
CREATE FUNCTION llm.posting_date(call_seq bigint) RETURNS date LANGUAGE SQL STABLE AS $$
    SELECT posting_day FROM llm.credit_dates WHERE first_seq<=call_seq ORDER BY first_seq DESC LIMIT 1
$$;
CREATE FUNCTION llm.finished_date(finished bigint, zone text, fixed_seconds bigint)
RETURNS date LANGUAGE SQL STABLE AS $$
    SELECT CASE WHEN fixed_seconds IS NULL THEN (to_timestamp(finished/1000.0) AT TIME ZONE zone)::date
           ELSE (to_timestamp(finished/1000.0) AT TIME ZONE make_interval(secs=>fixed_seconds))::date END
$$;
CREATE VIEW platform.credit_calls AS
    SELECT c.seq,c.call_id,c.user_id,c.finished,c.debited,llm.posting_date(c.seq) AS posting_day,
           llm.finished_date(c.finished,k.zone,k.fixed_seconds) AS finished_day
    FROM llm.usage_calls c CROSS JOIN platform.credit_calendar k
    WHERE c.debited>0 AND c.seq>k.usage_floor;
CREATE VIEW platform.credit_usage_days AS
    SELECT posting_day,user_id,finished_day,debited,calls FROM llm.credit_totals;
CREATE VIEW platform.credit_usage_bounds AS
    SELECT posting_day, first_seq FROM llm.credit_dates;
CREATE VIEW platform.credit_usage_sequences AS SELECT seq FROM llm.usage_calls;
CREATE VIEW platform.credit_progress AS
    SELECT p.applied,u.high,s.gap_from,s.gap_to FROM platform.credit_usage_limit u
    LEFT JOIN llm.credit_progress p ON p.singleton
    LEFT JOIN llm.storage_state s ON s.id=1;
GRANT SELECT ON platform.credit_calls,platform.credit_usage_days,platform.credit_progress,
    platform.credit_usage_bounds,platform.credit_usage_sequences TO xa_mass_runtime;

CREATE VIEW platform.credit_receipts AS
    SELECT user_id,posting_day,CASE WHEN kind='correction' THEN
        CASE WHEN delta>0 THEN 'correction_in' ELSE 'correction_out' END ELSE kind END AS source,
        request_id AS id,delta,created_at,actor AS related
    FROM platform.credit_adjustments WHERE applied AND posting_day IS NOT NULL
    UNION ALL
    SELECT user_id,posting_day,'batch',ledger_id,-amount,created_at,task_id
    FROM batch_checks.task_charges WHERE charged_task IS NOT NULL AND posting_day IS NOT NULL
    UNION ALL
    SELECT user_id,posting_day,'transfer_in',request_id,gift,created_at,agent_id
    FROM llm.invitation_enrollments WHERE gift>0 AND posting_day IS NOT NULL
    UNION ALL
    SELECT agent_id,posting_day,'transfer_out',request_id,-gift,created_at,user_id
    FROM llm.invitation_enrollments WHERE gift>0 AND posting_day IS NOT NULL;

GRANT SELECT,INSERT ON platform.credit_calendar,platform.credit_days,llm.credit_dates TO xa_mass_runtime;
GRANT SELECT ON platform.credit_receipts,platform.credit_usage_limit TO xa_mass_runtime;
REVOKE UPDATE,DELETE ON llm.invitation_enrollments FROM xa_mass_runtime;
REVOKE UPDATE,INSERT ON platform.credit_accounts FROM xa_mass_runtime;
GRANT INSERT(user_id,balance,updated_at),UPDATE(balance,updated_at,posting_day,opening,incoming,outgoing,start_version,version)
    ON platform.credit_accounts TO xa_mass_runtime;
