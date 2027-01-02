SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- Keep (provider, model) as the identity of every existing grant. One old
-- channel becomes one route, even when another channel has the same endpoint.
CREATE TABLE IF NOT EXISTS llm.api_provider_protocols (
    provider text NOT NULL REFERENCES llm.api_providers,
    protocol text NOT NULL CHECK (protocol IN ('anthropic_messages', 'openai_responses', 'seedance')),
    address_mode text NOT NULL CHECK (address_mode IN ('fixed', 'host')),
    endpoint text,
    authentication text NOT NULL,
    PRIMARY KEY(provider, protocol),
    CHECK ((address_mode = 'fixed') = (endpoint IS NOT NULL))
);
CREATE TABLE IF NOT EXISTS llm.protocol_model_mappings (
    provider text NOT NULL,
    protocol text NOT NULL,
    model text NOT NULL,
    upstream text NOT NULL,
    PRIMARY KEY(provider, protocol, model),
    FOREIGN KEY(provider, protocol) REFERENCES llm.api_provider_protocols,
    FOREIGN KEY(provider, model) REFERENCES llm.api_provider_models
);
INSERT INTO llm.api_provider_protocols
    SELECT id, protocol, address_mode, endpoint, authentication FROM llm.api_providers;
INSERT INTO llm.protocol_model_mappings
    SELECT m.provider, p.protocol, m.model, m.upstream
    FROM llm.api_provider_models m JOIN llm.api_providers p ON p.id = m.provider;

-- Preserve the exact adopted revision, address and mapping (which may be
-- narrower than the latest template), plus the original credential AAD.
CREATE TABLE IF NOT EXISTS llm.builtin_channel_protocols (
    channel text NOT NULL REFERENCES llm.builtin_channels ON DELETE CASCADE,
    protocol text NOT NULL CHECK (protocol IN ('anthropic_messages', 'openai_responses', 'seedance')),
    address_mode text NOT NULL CHECK (address_mode IN ('fixed', 'host')),
    endpoint text NOT NULL,
    authentication text NOT NULL,
    mapping text NOT NULL,
    PRIMARY KEY(channel, protocol)
);
INSERT INTO llm.builtin_channel_protocols
    SELECT b.id, p.protocol, coalesce(b.address_mode, 'fixed'), b.endpoint, b.authentication, b.mapping
    FROM llm.builtin_channels b JOIN llm.api_providers p ON p.id = b.definition;

-- Offline cutover. One ordinal sequence spans both protocols for an instance.
ALTER TABLE llm.instance_models ADD COLUMN IF NOT EXISTS protocol text;
UPDATE llm.instance_models m SET protocol = b.protocol
FROM llm.provider_instances p JOIN llm.builtin_channel_protocols b ON b.channel = p.channel
WHERE p.host = m.host AND p.id = m.instance;
-- The Host is offline. Rebuild only this instance-local PK in Flyway's
-- transaction. The unique ordinal and credential relations are unchanged.
-- squawk-ignore ban-drop-constraint
ALTER TABLE llm.instance_models DROP CONSTRAINT IF EXISTS instance_models_pkey;
-- squawk-ignore prefer-robust-stmts,adding-serial-primary-key-field
ALTER TABLE llm.instance_models ADD PRIMARY KEY(host, instance, protocol, model);

-- After backfill the contract fence below excludes all previous writers.
-- squawk-ignore ban-drop-column
ALTER TABLE llm.api_provider_models DROP COLUMN IF EXISTS upstream;
-- squawk-ignore ban-drop-column
ALTER TABLE llm.api_providers DROP COLUMN IF EXISTS protocol;
-- squawk-ignore ban-drop-column
ALTER TABLE llm.api_providers DROP COLUMN IF EXISTS address_mode;
-- squawk-ignore ban-drop-column
ALTER TABLE llm.api_providers DROP COLUMN IF EXISTS endpoint;
-- squawk-ignore ban-drop-column
ALTER TABLE llm.api_providers DROP COLUMN IF EXISTS authentication;
-- squawk-ignore ban-drop-column
ALTER TABLE llm.builtin_channels DROP COLUMN IF EXISTS address_mode;
-- squawk-ignore ban-drop-column
ALTER TABLE llm.builtin_channels DROP COLUMN IF EXISTS endpoint;
-- squawk-ignore ban-drop-column
ALTER TABLE llm.builtin_channels DROP COLUMN IF EXISTS authentication;
-- squawk-ignore ban-drop-column
ALTER TABLE llm.builtin_channels DROP COLUMN IF EXISTS mapping;
UPDATE platform.deployment SET minimum_runtime_contract=18 WHERE minimum_runtime_contract<18;
