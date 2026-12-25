SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- An existing custom role must never silently become a commercial account.
DO $$
BEGIN
    IF EXISTS (SELECT FROM platform.roles WHERE role_id = 'llm-agent') THEN
        RAISE EXCEPTION 'Reserved XA LLM role llm-agent is already defined';
    END IF;
END $$;

CREATE TABLE IF NOT EXISTS llm.customer_agents (
    customer_user_id text PRIMARY KEY REFERENCES platform.users(user_id),
    agent_user_id text NOT NULL REFERENCES platform.users(user_id),
    created_at bigint NOT NULL,
    created_by text NOT NULL REFERENCES platform.users(user_id),
    CONSTRAINT customer_agents_by_agent UNIQUE (agent_user_id, customer_user_id),
    CHECK (customer_user_id <> agent_user_id)
);

-- Older directory writers cannot protect the two account roles after an assignment.
UPDATE platform.deployment SET minimum_runtime_contract = 3 WHERE minimum_runtime_contract < 3;
