SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- One durable configuration per source. The public link may rotate independently of the totals.
CREATE TABLE IF NOT EXISTS llm.invitations (
    invitation_id uuid PRIMARY KEY,
    agent_id text REFERENCES platform.users(user_id),
    token text UNIQUE NOT NULL,
    revision bigint NOT NULL CHECK (revision > 0),
    enabled boolean NOT NULL,
    group_identity uuid NOT NULL,
    offer_revision text NOT NULL,
    gift numeric(38,0) NOT NULL CHECK (gift >= 0),
    budget numeric(38,0) CHECK (budget >= 0),
    max_enrollments integer CHECK (max_enrollments > 0),
    enrolled integer NOT NULL DEFAULT 0 CHECK (enrolled >= 0),
    granted numeric(38,0) NOT NULL DEFAULT 0 CHECK (granted >= 0),
    created_at bigint NOT NULL,
    updated_at bigint NOT NULL,
    UNIQUE NULLS NOT DISTINCT (agent_id),
    CHECK (agent_id IS NOT NULL OR (gift=0 AND budget IS NULL))
);

-- Independent of mutable bindings, link settings and model Usage.
CREATE TABLE IF NOT EXISTS llm.invitation_enrollments (
    request_id uuid PRIMARY KEY,
    request_digest text NOT NULL,
    invitation_id uuid NOT NULL REFERENCES llm.invitations(invitation_id),
    revision bigint NOT NULL,
    user_id text NOT NULL UNIQUE REFERENCES llm.customers(user_id),
    agent_id text REFERENCES platform.users(user_id),
    group_identity uuid NOT NULL,
    gift numeric(38,0) NOT NULL CHECK (gift >= 0),
    github_claim text UNIQUE,
    google_claim text UNIQUE,
    created_at bigint NOT NULL,
    CHECK (gift=0 OR (agent_id IS NOT NULL AND agent_id<>user_id))
);

GRANT SELECT, INSERT, UPDATE ON llm.invitations TO xa_mass_runtime;
GRANT SELECT, INSERT ON llm.invitation_enrollments TO xa_mass_runtime;
