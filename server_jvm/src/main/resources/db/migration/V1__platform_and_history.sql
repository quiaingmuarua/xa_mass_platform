CREATE SCHEMA history;
CREATE SCHEMA llm;
CREATE SCHEMA batch_checks;

CREATE TABLE platform.deployment (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    deployment_id text NOT NULL CHECK (deployment_id <> ''),
    redis_scope text NOT NULL CHECK (redis_scope <> ''),
    ready boolean NOT NULL DEFAULT false,
    run_id uuid
);

CREATE TABLE platform.pool_refill_policies (
  service TEXT NOT NULL, worker_group TEXT NOT NULL, pool TEXT NOT NULL,
  revision bigint NOT NULL CHECK (revision > 0),
  policy_json TEXT NOT NULL, modified_by TEXT NOT NULL, modified_at bigint NOT NULL,
  PRIMARY KEY(service, worker_group, pool)
);

CREATE TABLE platform.roles (
  role_id TEXT PRIMARY KEY,
  ordinal INTEGER NOT NULL UNIQUE,
  label TEXT NOT NULL,
  permissions_json TEXT NOT NULL,
  task_scope TEXT NOT NULL,
  project_scope TEXT NOT NULL,
  home TEXT NOT NULL
);

CREATE TABLE platform.users (
  user_id TEXT PRIMARY KEY,
  ordinal INTEGER NOT NULL UNIQUE,
  display_name TEXT NOT NULL,
  role_id TEXT NOT NULL REFERENCES platform.roles(role_id),
  access_key_sha256 TEXT UNIQUE,
  worker_provider boolean NOT NULL DEFAULT false
);

CREATE TABLE platform.user_projects (
  user_id TEXT NOT NULL REFERENCES platform.users(user_id) ON DELETE CASCADE,
  ordinal INTEGER NOT NULL,
  project_id TEXT NOT NULL,
  PRIMARY KEY (user_id, project_id),
  UNIQUE (user_id, ordinal)
);

CREATE TABLE platform.projects (
  project_id TEXT PRIMARY KEY,
  ordinal INTEGER NOT NULL UNIQUE,
  definition_json TEXT NOT NULL
);

CREATE TABLE platform.project_bootstrap (
  initialized INTEGER PRIMARY KEY CHECK (initialized = 1)
);

CREATE TABLE platform.pools (
  pool_name TEXT PRIMARY KEY,
  ordinal INTEGER NOT NULL UNIQUE,
  definition_json TEXT NOT NULL
);

CREATE TABLE history.task_history (
  history_id TEXT PRIMARY KEY, scope TEXT NOT NULL, task_id TEXT NOT NULL,
  project_id TEXT, creator_id TEXT, input_owner TEXT,
  terminated_at bigint NOT NULL, expires_at bigint NOT NULL,
  snapshot TEXT NOT NULL, published_at bigint,
  item_rows bigint NOT NULL DEFAULT 0, result_rows bigint NOT NULL DEFAULT 0);

CREATE TABLE history.task_history_rows (
  history_id TEXT NOT NULL REFERENCES history.task_history(history_id) ON DELETE CASCADE,
  message_id TEXT NOT NULL, ordinal bigint NOT NULL, item TEXT, item_state TEXT, result TEXT,
  PRIMARY KEY(history_id, message_id), UNIQUE(history_id,ordinal), CHECK(item IS NOT NULL OR result IS NOT NULL));

CREATE INDEX history_listing ON history.task_history(scope, terminated_at DESC, history_id DESC);
CREATE INDEX history_project_listing ON history.task_history(scope, project_id, creator_id, terminated_at DESC, history_id DESC);
CREATE INDEX history_expiry ON history.task_history(expires_at, history_id);

CREATE TABLE batch_checks.configuration (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    document text NOT NULL,
    fingerprint text NOT NULL,
    revision bigint NOT NULL CHECK (revision > 0),
    modified_at timestamptz NOT NULL DEFAULT transaction_timestamp()
);
