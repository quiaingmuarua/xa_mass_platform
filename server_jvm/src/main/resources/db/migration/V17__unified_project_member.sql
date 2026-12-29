SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '90s';

-- Contract 9 admits platform.use by role and cannot project a restricted member.
UPDATE platform.deployment SET minimum_runtime_contract=10 WHERE minimum_runtime_contract<10;

DO $$
DECLARE
    previous platform.roles%ROWTYPE;
    baseline jsonb;
BEGIN
    -- db init applies Flyway before installing the current seed.
    SELECT * INTO previous FROM platform.roles WHERE role_id='operator';
    IF NOT FOUND THEN
        IF EXISTS (SELECT FROM platform.deployment) OR EXISTS (SELECT FROM platform.roles) THEN
            RAISE EXCEPTION 'Missing previous platform preset';
        END IF;
        RETURN;
    END IF;
    baseline := previous.permissions_json::jsonb;
    IF NOT EXISTS (SELECT FROM platform.roles WHERE role_id='admin' AND project_scope='all'
                   AND jsonb_exists_all(permissions_json::jsonb, ARRAY['users.manage','platform.manage','platform.use']))
       OR previous.task_scope <> 'own' OR previous.project_scope <> 'assigned'
       OR jsonb_typeof(baseline) <> 'array' OR NOT jsonb_exists(baseline, 'platform.use')
       OR jsonb_array_length(baseline) <> (SELECT count(DISTINCT p) FROM jsonb_array_elements_text(baseline) p)
       OR EXISTS (SELECT FROM platform.users JOIN platform.user_projects USING (user_id)
                  WHERE role_id='member' AND project_id<>'chat')
       OR EXISTS (SELECT FROM jsonb_array_elements_text(baseline) p WHERE p NOT IN
          ('platform.use','console.view','credits.view','chat.use','messages.use','batch-checks.tasks',
           'runtime.view','batch-checks.configuration','batch-checks.diagnostics'))
       OR EXISTS (SELECT FROM platform.roles WHERE role_id='member' AND
          (task_scope <> 'own' OR project_scope <> 'assigned' OR permissions_json::jsonb <> '["chat.use"]'::jsonb))
       OR EXISTS (SELECT FROM platform.users u WHERE role_id IN ('operator','member') AND
          (all_projects OR EXISTS (SELECT FROM platform.user_worker_groups g WHERE g.user_id=u.user_id))) THEN
        RAISE EXCEPTION 'Reconcile incompatible account scopes before migration';
    END IF;
    -- Exceptional grants are checked against the target host configuration under
    -- the deployment lock. Never turn them into a grant for future members.
    baseline := baseline - ARRAY['runtime.view','batch-checks.configuration','batch-checks.diagnostics'];
    IF EXISTS (SELECT FROM platform.roles WHERE role_id='member') AND NOT jsonb_exists(baseline,'chat.use') THEN
        IF EXISTS (SELECT FROM platform.users JOIN platform.user_projects USING (user_id)
                   WHERE role_id='operator' AND project_id='chat') THEN
            RAISE EXCEPTION 'Cannot add chat.use to a previously ineligible account';
        END IF;
        baseline := baseline || '["chat.use"]'::jsonb;
    END IF;
    INSERT INTO platform.roles(role_id, ordinal, label, permissions_json, task_scope, project_scope, home)
        VALUES ('member', (SELECT max(ordinal)+1 FROM platform.roles), '普通成员', baseline::text,
                'own','assigned','/?view=home')
        ON CONFLICT(role_id) DO UPDATE SET label=excluded.label, permissions_json=excluded.permissions_json,
                home=excluded.home;
    UPDATE platform.users SET role_id='member' WHERE role_id='operator';
    DELETE FROM platform.roles WHERE role_id='operator';
    -- Keep insertion positions dense despite the unique ordinal constraint.
    WITH positions AS (SELECT role_id, row_number() OVER (ORDER BY ordinal) AS pos FROM platform.roles)
        UPDATE platform.roles r SET ordinal=-positions.pos FROM positions WHERE r.role_id=positions.role_id;
    UPDATE platform.roles SET ordinal=-ordinal-1;
END $$;
