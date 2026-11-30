-- V20: workspace AI configuration (UC-16 first slice; closes the UC-15 step 2 deviation
-- "AI settings/budget/credentials", ADR-014 + ADR-016).
-- ai_enabled is the workspace opt-in. AI stays DISABLED until opt-in + model + processing
-- region + spending cap + sealed API credential are ALL configured (ADR-016); that rule is
-- enforced fail-closed in AiSettingsService, never inferred from location or subscription.
-- The API key is sealed AES-256-GCM (ADR-007) with AAD "<slug>:ai:api-key", so a ciphertext
-- cannot be replayed against another workspace or purpose; the content export redacts every
-- ai_secret_* column by name (cipher|nonce|key_id|secret rule). Dialect kept compatible with
-- H2 in PostgreSQL mode (tests).
ALTER TABLE workspace ADD COLUMN ai_enabled BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE workspace ADD COLUMN ai_model VARCHAR(120);
ALTER TABLE workspace ADD COLUMN ai_region VARCHAR(60);
ALTER TABLE workspace ADD COLUMN ai_budget_cents INTEGER;
ALTER TABLE workspace ADD COLUMN ai_secret_cipher TEXT;
ALTER TABLE workspace ADD COLUMN ai_secret_nonce VARCHAR(64);
ALTER TABLE workspace ADD COLUMN ai_secret_key_id VARCHAR(32);
