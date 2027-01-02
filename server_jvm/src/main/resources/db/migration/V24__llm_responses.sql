SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- Flyway's offline transaction replaces V16's check without changing any channel or grant.
-- squawk-ignore ban-drop-constraint
ALTER TABLE llm.api_providers DROP CONSTRAINT IF EXISTS api_providers_protocol_check;
ALTER TABLE llm.api_providers ADD CONSTRAINT api_providers_protocol_check
    CHECK (protocol IN ('anthropic_messages', 'openai_responses', 'seedance')) NOT VALID;
ALTER TABLE llm.api_providers VALIDATE CONSTRAINT api_providers_protocol_check;

UPDATE platform.deployment SET minimum_runtime_contract=17 WHERE minimum_runtime_contract<17;
