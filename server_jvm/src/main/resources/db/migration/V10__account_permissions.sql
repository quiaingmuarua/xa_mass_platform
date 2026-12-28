SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

ALTER TABLE platform.users ADD COLUMN IF NOT EXISTS all_projects boolean NOT NULL DEFAULT false;
CREATE TABLE IF NOT EXISTS platform.enrollments (
    request_id text PRIMARY KEY,
    project_id text NOT NULL,
    user_id text NOT NULL,
    display_name text NOT NULL,
    existing boolean NOT NULL,
    claim_hash text NOT NULL,
    expires_at bigint NOT NULL,
    agent_id text REFERENCES platform.users,
    offer text,
    grant_version text,
    completed boolean NOT NULL DEFAULT false,
    -- Expiration and direct claim lookups have different leading keys.
    CONSTRAINT enrollments_expiry UNIQUE (expires_at, request_id)
);

-- Customer membership survives role, key and group changes, including direct customers with zero calls.
CREATE TABLE IF NOT EXISTS llm.customers (
    user_id text PRIMARY KEY REFERENCES platform.users
);
-- Use the existing group PK for cascading deletes. Only the immutable UUID
-- authorizes an offer, including when the same public ID is later reused.
CREATE TABLE IF NOT EXISTS llm.agent_offers (
    agent_id text NOT NULL REFERENCES platform.users,
    group_id text NOT NULL REFERENCES llm.user_groups(id) ON DELETE CASCADE,
    group_identity uuid NOT NULL,
    revision uuid NOT NULL DEFAULT gen_random_uuid(),
    PRIMARY KEY (agent_id, group_identity),
    UNIQUE (group_id, agent_id)
);

-- A clean install seeds its directory after Flyway completes. Existing installations
-- are upgraded offline with the provider IDs read from the bound Redis scope.
DO $$
DECLARE
    ordinal_base integer;
    conflicts text;
BEGIN
    IF NOT EXISTS (SELECT FROM platform.roles) THEN RETURN; END IF;
    IF EXISTS (SELECT FROM platform.roles WHERE role_id IN ('member','member-issuer','supplier','agent','agent-reader')) THEN
        RAISE EXCEPTION 'Account migration conflicts with an existing role ID. Reconcile before upgrade.';
    END IF;
    CREATE TEMP TABLE supply_users ON COMMIT DROP AS
        SELECT user_id FROM platform.user_worker_groups
        UNION SELECT user_id FROM platform.users WHERE worker_provider
        UNION SELECT user_id FROM llm.remote_approvals
        UNION SELECT unnest(string_to_array(current_setting('xa_mass.provider_owners',true),','));
    SELECT string_agg(s.user_id,',' ORDER BY s.user_id) INTO conflicts
        FROM supply_users s LEFT JOIN platform.users u USING(user_id)
        WHERE u.role_id IS DISTINCT FROM 'operator'
        OR EXISTS (SELECT FROM platform.user_projects p WHERE p.user_id = s.user_id)
        OR EXISTS (SELECT FROM llm.group_members g WHERE g.user_id = s.user_id)
        OR EXISTS (SELECT FROM llm.personal_keys k WHERE k.user_id = s.user_id)
        OR EXISTS (SELECT FROM llm.customer_agents a WHERE s.user_id IN (a.customer_user_id,a.agent_user_id));
    IF conflicts IS NOT NULL THEN
        RAISE EXCEPTION 'Split mixed accounts or reconcile missing Worker owners before migration (%)', conflicts;
    END IF;

    INSERT INTO llm.customers SELECT user_id FROM platform.users WHERE role_id='llm-member';
    UPDATE platform.users SET all_projects=true WHERE role_id='admin';
    UPDATE platform.roles SET permissions_json =
        (permissions_json::jsonb || CASE WHEN role_id='admin'
            THEN '["platform.use","platform.manage","projects.manage","projects.observe"]'::jsonb
            ELSE '["platform.use"]'::jsonb END)::text
        WHERE role_id IN ('admin','operator');
    SELECT max(ordinal)+1 INTO ordinal_base FROM platform.roles;
    INSERT INTO platform.roles VALUES
        ('supplier',ordinal_base,'供应商','["workers.provide"]','own','assigned','/?view=supply'),
        ('agent',ordinal_base+1,'代理商','["chat.customers.view","customers.create"]','own','assigned','/llm/customers');
    UPDATE platform.users SET role_id='supplier' WHERE user_id IN (SELECT user_id FROM supply_users);
    INSERT INTO platform.roles SELECT 'member',ordinal_base+2,'项目成员',permissions_json,task_scope,project_scope,home
        FROM platform.roles WHERE role_id='llm-member';
    INSERT INTO platform.roles SELECT 'member-issuer',ordinal_base+3,'委托开户',permissions_json,task_scope,project_scope,home
        FROM platform.roles WHERE role_id='llm-admin';
    INSERT INTO platform.roles SELECT 'agent-reader',ordinal_base+4,'客户只读',permissions_json,task_scope,project_scope,'/llm/customers'
        FROM platform.roles WHERE role_id='llm-agent';
    INSERT INTO platform.user_projects SELECT user_id,0,'chat' FROM platform.users WHERE role_id='llm-agent';
    UPDATE platform.users SET role_id=CASE role_id WHEN 'llm-admin' THEN 'member-issuer'
        WHEN 'llm-agent' THEN 'agent-reader' ELSE 'member' END WHERE role_id IN ('llm-member','llm-admin','llm-agent');
    DELETE FROM platform.roles WHERE role_id IN ('llm-member','llm-admin','llm-agent');
    -- Keep the ordinal append convention used by the directory writer.
    WITH positions AS (SELECT role_id,row_number() OVER(ORDER BY ordinal)-1 AS pos FROM platform.roles)
        UPDATE platform.roles r SET ordinal= -positions.pos-1 FROM positions WHERE r.role_id=positions.role_id;
    UPDATE platform.roles SET ordinal= -ordinal-1;
END $$;
UPDATE platform.deployment SET minimum_runtime_contract=4 WHERE minimum_runtime_contract < 4;
