-- Only an explicitly staged compatibility break may raise the minimum contract.
ALTER TABLE platform.deployment
    ADD COLUMN minimum_runtime_contract integer NOT NULL DEFAULT 1 CHECK (minimum_runtime_contract > 0),
    ADD COLUMN validated_rank integer NOT NULL DEFAULT 0 CHECK (validated_rank >= 0);
