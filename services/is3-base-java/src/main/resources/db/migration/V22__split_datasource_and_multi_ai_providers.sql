ALTER TABLE platform_integration_config
    DROP CONSTRAINT IF EXISTS platform_integration_config_provider_check;

ALTER TABLE platform_integration_config
    ADD CONSTRAINT platform_integration_config_provider_check
    CHECK (provider IN ('cdse', 'tianditu', 'openai', 'gemini', 'deepseek', 'qwen', 'cloudflare_ai'));

ALTER TABLE platform_integration_config
    ADD COLUMN IF NOT EXISTS category TEXT NOT NULL DEFAULT 'data_source'
    CHECK (category IN ('data_source', 'ai_provider'));

ALTER TABLE platform_integration_config
    ADD COLUMN IF NOT EXISTS is_default BOOLEAN NOT NULL DEFAULT false;

UPDATE platform_integration_config
SET category = 'ai_provider',
    is_default = true
WHERE provider = 'cloudflare_ai';

UPDATE platform_integration_config
SET category = 'data_source'
WHERE provider IN ('cdse', 'tianditu');

CREATE UNIQUE INDEX IF NOT EXISTS uq_integration_default_per_category
    ON platform_integration_config (category)
    WHERE is_default = true;
