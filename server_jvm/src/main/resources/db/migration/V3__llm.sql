CREATE TABLE llm.settings (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    definitions_revision bigint NOT NULL DEFAULT 0,
    makers_locked boolean NOT NULL DEFAULT false,
    default_model text NOT NULL DEFAULT '',
    consumption_revision bigint NOT NULL DEFAULT 0,
    approval_revision bigint NOT NULL DEFAULT 0,
    recommended text NOT NULL DEFAULT '',
    supply_revision bigint NOT NULL DEFAULT 0,
    builtin_host text,
    readonly_supply boolean NOT NULL DEFAULT false
);
INSERT INTO llm.settings DEFAULT VALUES;

CREATE TABLE llm.model_providers (
    id text PRIMARY KEY,
    label text NOT NULL
);
CREATE TABLE llm.actual_models (
    id text PRIMARY KEY,
    provider text NOT NULL REFERENCES llm.model_providers,
    label text,
    coding_only boolean NOT NULL
);
CREATE TABLE llm.model_aliases (
    alias text PRIMARY KEY,
    model text NOT NULL REFERENCES llm.actual_models,
    ordinal integer NOT NULL,
    UNIQUE(model,ordinal)
);
CREATE TABLE llm.api_providers (
    id text PRIMARY KEY,
    label text NOT NULL,
    address_mode text NOT NULL,
    endpoint text,
    authentication text NOT NULL,
    revision bigint NOT NULL
);
CREATE TABLE llm.api_provider_models (
    provider text NOT NULL REFERENCES llm.api_providers,
    model text NOT NULL REFERENCES llm.actual_models,
    upstream text NOT NULL,
    PRIMARY KEY(provider,model)
);
CREATE TABLE llm.desktop_mappings (
    maker text PRIMARY KEY REFERENCES llm.model_providers,
    enabled boolean NOT NULL,
    ordered_aliases text NOT NULL
);

CREATE TABLE llm.user_groups (
    id text PRIMARY KEY,
    name text NOT NULL,
    description text NOT NULL,
    enabled boolean NOT NULL,
    revision bigint NOT NULL
);
CREATE TABLE llm.group_channels (
    group_id text NOT NULL REFERENCES llm.user_groups ON DELETE CASCADE,
    provider text NOT NULL REFERENCES llm.api_providers,
    scope text NOT NULL CHECK (scope IN ('all','selected')),
    PRIMARY KEY(group_id,provider)
);
CREATE TABLE llm.group_channel_models (
    group_id text NOT NULL,
    provider text NOT NULL,
    model text NOT NULL,
    PRIMARY KEY(group_id,provider,model),
    FOREIGN KEY(group_id,provider) REFERENCES llm.group_channels ON DELETE CASCADE,
    FOREIGN KEY(provider,model) REFERENCES llm.api_provider_models
);
CREATE TABLE llm.group_defaults (
    group_id text NOT NULL,
    maker text NOT NULL REFERENCES llm.model_providers,
    provider text NOT NULL,
    PRIMARY KEY(group_id,maker),
    FOREIGN KEY(group_id,provider) REFERENCES llm.group_channels ON DELETE CASCADE
);
CREATE TABLE llm.group_members (
    user_id text PRIMARY KEY REFERENCES platform.users,
    group_id text NOT NULL REFERENCES llm.user_groups DEFERRABLE INITIALLY DEFERRED
);
CREATE TABLE llm.personal_keys (
    id text PRIMARY KEY,
    user_id text NOT NULL REFERENCES platform.users,
    credential_hash text NOT NULL UNIQUE,
    name text NOT NULL,
    revision bigint NOT NULL,
    created_at text NOT NULL
);
CREATE TABLE llm.key_assignments (
    key_id text NOT NULL REFERENCES llm.personal_keys ON DELETE CASCADE,
    maker text NOT NULL REFERENCES llm.model_providers,
    provider text REFERENCES llm.api_providers,
    PRIMARY KEY(key_id,maker)
);
CREATE TABLE llm.remote_approvals (
    user_id text NOT NULL REFERENCES platform.users,
    host text NOT NULL,
    local_id text NOT NULL,
    definition text NOT NULL REFERENCES llm.api_providers,
    review text,
    PRIMARY KEY(user_id,host,local_id)
);

CREATE TABLE llm.builtin_channels (
    id text PRIMARY KEY,
    definition text NOT NULL REFERENCES llm.api_providers,
    revision bigint NOT NULL,
    endpoint text NOT NULL,
    authentication text NOT NULL,
    address_mode text,
    mapping text NOT NULL
);
CREATE TABLE llm.provider_instances (
    host text NOT NULL,
    id text NOT NULL,
    channel text NOT NULL REFERENCES llm.builtin_channels,
    capacity integer NOT NULL,
    enabled boolean NOT NULL,
    usage_type text,
    quota text,
    quota_binding text,
    PRIMARY KEY(host,id)
);
CREATE TABLE llm.instance_models (
    host text NOT NULL,
    instance text NOT NULL,
    model text NOT NULL REFERENCES llm.actual_models,
    ordinal integer NOT NULL,
    PRIMARY KEY(host,instance,model),
    UNIQUE(host,instance,ordinal),
    FOREIGN KEY(host,instance) REFERENCES llm.provider_instances ON DELETE CASCADE
);
CREATE TABLE llm.instance_credentials (
    host text NOT NULL,
    instance text NOT NULL,
    credential_id uuid NOT NULL UNIQUE,
    key_version integer NOT NULL,
    nonce bytea NOT NULL CHECK(octet_length(nonce)=12),
    ciphertext bytea NOT NULL,
    PRIMARY KEY(host,instance),
    UNIQUE(key_version,nonce),
    FOREIGN KEY(host,instance) REFERENCES llm.provider_instances ON DELETE CASCADE
);
CREATE TABLE llm.retired_instances (
    host text NOT NULL,
    id text NOT NULL,
    PRIMARY KEY(host,id)
);
