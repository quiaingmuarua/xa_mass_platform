SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- The previous binary cannot dispatch or reconcile tasks on the new protocol.
UPDATE platform.deployment SET minimum_runtime_contract=13 WHERE minimum_runtime_contract<13;

ALTER TABLE llm.api_providers DROP CONSTRAINT IF EXISTS api_providers_protocol_check;
ALTER TABLE llm.api_providers ADD CONSTRAINT api_providers_protocol_check
    CHECK (protocol IN ('anthropic_messages','seedance','newapi_video')) NOT VALID;
ALTER TABLE llm.api_providers VALIDATE CONSTRAINT api_providers_protocol_check;
