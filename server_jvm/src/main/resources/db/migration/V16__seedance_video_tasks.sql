SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- An older Runtime would advertise video-only models as Messages and cannot drain them.
UPDATE platform.deployment SET minimum_runtime_contract=9 WHERE minimum_runtime_contract<9;
ALTER TABLE llm.actual_models ADD COLUMN IF NOT EXISTS kind text NOT NULL DEFAULT 'chat' CHECK (kind IN ('chat','video'));
ALTER TABLE llm.api_providers ADD COLUMN IF NOT EXISTS protocol text NOT NULL DEFAULT 'anthropic_messages'
    CHECK (protocol IN ('anthropic_messages','seedance'));

ALTER TABLE llm.provider_instances ADD COLUMN IF NOT EXISTS stop_video boolean NOT NULL DEFAULT false;

-- A retained task survives personal key removal and physical RPC task rotation.
-- No prompt, upstream key, client secret or signed download URL belongs here.
CREATE TABLE IF NOT EXISTS llm.video_tasks (
    id text PRIMARY KEY,
    user_id text NOT NULL REFERENCES platform.users(user_id),
    key_id text NOT NULL,
    model text NOT NULL,
    requested_model text NOT NULL,
    channel text NOT NULL,
    host text,
    instance text,
    upstream_id text,
    state text NOT NULL CHECK (state IN ('submitting','uncertain','rejected','queued','running','succeeded','failed','cancelled','expired')),
    submitted_at bigint NOT NULL,
    created_at bigint NOT NULL,
    updated_at bigint NOT NULL,
    details jsonb NOT NULL DEFAULT '{}',
    completion_tokens bigint CHECK (completion_tokens >= 0),
    total_tokens bigint CHECK (total_tokens >= 0),
    error_code text,
    deleted_at bigint,
    UNIQUE(host,instance,upstream_id),
    CHECK (upstream_id IS NULL OR (host IS NOT NULL AND instance IS NOT NULL)),
    CHECK ((upstream_id IS NULL) = (state IN ('submitting','uncertain','rejected')))
);
-- The new table and its empty indexes become visible in the same Flyway transaction.
-- No prior writer can be blocked here and PostgreSQL forbids CONCURRENTLY inside this transaction.
-- squawk-ignore require-concurrent-index-creation
CREATE INDEX IF NOT EXISTS video_key_time ON llm.video_tasks(user_id,key_id,submitted_at DESC,id DESC);
-- squawk-ignore require-concurrent-index-creation
CREATE INDEX IF NOT EXISTS video_user_time ON llm.video_tasks(user_id,submitted_at DESC,id DESC);
-- squawk-ignore require-concurrent-index-creation
CREATE INDEX IF NOT EXISTS video_unfinished ON llm.video_tasks(state,submitted_at)
    WHERE state IN ('queued','running','submitting','uncertain');
GRANT SELECT, INSERT, UPDATE ON llm.video_tasks TO xa_mass_runtime;
