SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

CREATE TABLE IF NOT EXISTS platform.user_worker_groups (
  user_id TEXT NOT NULL REFERENCES platform.users(user_id) ON DELETE CASCADE,
  worker_group_id TEXT NOT NULL,
  PRIMARY KEY (user_id, worker_group_id)
);
