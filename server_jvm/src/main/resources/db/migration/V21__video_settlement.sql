SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- Live holds only. An application keeps the durable business receipt.
CREATE TABLE IF NOT EXISTS platform.credit_holds (
    application text NOT NULL,
    business_id text NOT NULL,
    user_id text NOT NULL REFERENCES platform.users(user_id),
    amount numeric(38,0) NOT NULL CHECK (amount>0),
    reserved_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY(application,business_id)
);
GRANT SELECT,INSERT,DELETE ON platform.credit_holds TO xa_mass_runtime;

-- A previously granted video channel stays closed until the group administrator opts in.
ALTER TABLE llm.group_channels ADD COLUMN IF NOT EXISTS video_enabled boolean NOT NULL DEFAULT false;
ALTER TABLE llm.video_tasks
    ADD COLUMN IF NOT EXISTS quote jsonb,
    ADD COLUMN IF NOT EXISTS request_key text,
    ADD COLUMN IF NOT EXISTS request_digest text,
    ADD COLUMN IF NOT EXISTS finished_at bigint,
    ADD COLUMN IF NOT EXISTS review_code text,
    ADD COLUMN IF NOT EXISTS checked_at bigint,
    ADD COLUMN IF NOT EXISTS late_evidence boolean NOT NULL DEFAULT false;

-- The pilot task stock is small and the upgrade runs with the old owner stopped.
-- squawk-ignore require-concurrent-index-creation
CREATE UNIQUE INDEX IF NOT EXISTS video_request_key ON llm.video_tasks(user_id,key_id,request_key)
    WHERE request_key IS NOT NULL;
-- squawk-ignore require-concurrent-index-creation
CREATE INDEX IF NOT EXISTS video_review ON llm.video_tasks(submitted_at) WHERE review_code IS NOT NULL;

CREATE TABLE IF NOT EXISTS llm.video_receipts (
    task_id text PRIMARY KEY REFERENCES llm.video_tasks(id),
    receipt_seq bigint GENERATED ALWAYS AS IDENTITY,
    status text NOT NULL CHECK(status IN ('settled','released','waived','observation_only','free')),
    finished bigint NOT NULL,
    recorded_at bigint NOT NULL,
    standard numeric(38,0),
    consumption numeric(38,0),
    debited numeric(38,0) NOT NULL,
    posting_day date,
    actor text,
    reason text,
    request_id uuid UNIQUE,
    CHECK ((status='waived')=(request_id IS NOT NULL) AND (status='waived')=(actor IS NOT NULL)
           AND (status='waived')=(reason IS NOT NULL)),
    CHECK (debited>=0 AND (debited>0)=(posting_day IS NOT NULL)),
    CHECK (status='settled' AND consumption IS NOT NULL AND debited=consumption
           OR status<>'settled' AND debited=0)
);
-- squawk-ignore require-concurrent-index-creation
CREATE INDEX IF NOT EXISTS video_posted ON llm.video_receipts(posting_day) WHERE debited>0;
-- squawk-ignore require-concurrent-index-creation
CREATE INDEX IF NOT EXISTS video_completed ON llm.video_receipts(finished);
GRANT SELECT,INSERT ON llm.video_receipts TO xa_mass_runtime;

-- One indexed join per active page; no extra query per task. Terminal evidence
-- is append-only even when the user hides an old video.
CREATE VIEW llm.video_statement AS
    SELECT t.*, r.status AS receipt_status, r.standard, r.consumption, r.debited, r.posting_day,
           r.recorded_at, r.actor AS resolved_by, r.reason AS waiver_reason, r.request_id AS resolution_id,
           CASE WHEN r.status IS NOT NULL THEN r.status
                WHEN t.quote IS NULL THEN 'legacy'
                WHEN t.review_code IS NOT NULL THEN 'review'
                WHEN t.quote->>'mode'='paid' THEN 'reserved'
                ELSE t.quote->>'mode' END AS billing
    FROM llm.video_tasks t LEFT JOIN llm.video_receipts r ON t.id=r.task_id;

CREATE VIEW llm.video_holds AS
    SELECT t.key_id, h.user_id, h.amount, h.business_id
    FROM platform.credit_holds h JOIN llm.video_tasks t ON t.id=h.business_id
    WHERE h.application='llm.video';
GRANT SELECT ON llm.video_holds TO xa_mass_runtime;

-- Keep customer statements separate from Messages token statistics. Only finalized
-- successful service is reportable. The receipt ordinal is solely a stable tie
-- breaker for equal finish times, not a global commit watermark.
CREATE VIEW llm.customer_videos AS
    SELECT -r.receipt_seq AS seq, t.user_id, t.model, r.finished, t.completion_tokens AS video_tokens,
           r.consumption AS consumption_amount, r.debited,
           CASE WHEN r.status='free' THEN 'free' WHEN r.consumption IS NULL THEN 'unpriced'
                ELSE 'priced' END AS consumption_pricing,
           CASE WHEN r.status='settled' THEN 'charged' ELSE r.status END AS debit_status,
           'completed'::text AS outcome
    FROM llm.video_receipts r JOIN llm.video_tasks t ON t.id=r.task_id
    WHERE r.status IN ('settled','free','observation_only');
GRANT SELECT ON llm.video_statement, llm.customer_videos TO xa_mass_runtime;

CREATE VIEW platform.credit_videos AS
    SELECT t.user_id, v.task_id AS id, v.posting_day, v.finished,
           llm.finished_date(v.finished,k.zone,k.fixed_seconds) AS finished_day,v.debited
    FROM llm.video_receipts v JOIN llm.video_tasks t ON t.id=v.task_id
    CROSS JOIN platform.credit_calendar k WHERE v.debited>0;
GRANT SELECT ON platform.credit_videos TO xa_mass_runtime;
UPDATE platform.deployment SET minimum_runtime_contract=14 WHERE minimum_runtime_contract<14;
