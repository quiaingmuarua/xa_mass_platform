SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- Before V5 a false supplier flag also suspended approved LLM routes.
-- Only the first conversion can interpret that flag. After V5 it is always
-- false and withdrawing registration rights does not revoke a channel.
WITH suspended AS (
    UPDATE llm.remote_approvals a
       SET review = NULL
      FROM platform.users u
     WHERE u.user_id = a.user_id AND NOT u.worker_provider
       AND a.review IS NOT NULL
       AND EXISTS (
           SELECT 1 FROM platform.deployment d
           JOIN platform.flyway_schema_history h ON h.version = '5' AND h.type = 'SQL'
           WHERE d.validated_rank < h.installed_rank
       )
     RETURNING 1
)
UPDATE llm.settings
   SET approval_revision = approval_revision + 1,
       consumption_revision = consumption_revision + 1
 WHERE EXISTS (SELECT FROM suspended);
