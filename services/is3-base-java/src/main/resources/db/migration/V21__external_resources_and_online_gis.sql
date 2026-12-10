CREATE TABLE platform_integration_config (
    provider TEXT PRIMARY KEY CHECK (provider IN ('cdse', 'tianditu', 'cloudflare_ai')),
    enabled BOOLEAN NOT NULL DEFAULT true,
    config_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    secret_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    last_test_status TEXT,
    last_test_message TEXT,
    last_tested_at TIMESTAMPTZ,
    updated_by TEXT,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE online_gis_job (
    job_id TEXT PRIMARY KEY,
    project_id TEXT NOT NULL REFERENCES project(project_id),
    provider TEXT NOT NULL,
    layer_kind TEXT NOT NULL CHECK (layer_kind IN ('dem', 'sentinel2')),
    bbox_json JSONB NOT NULL,
    params_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    state TEXT NOT NULL CHECK (state IN ('running', 'succeeded', 'failed')),
    output_asset_id TEXT,
    output_asset_version TEXT,
    error_message TEXT,
    created_by TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at TIMESTAMPTZ
);

CREATE INDEX idx_online_gis_job_project ON online_gis_job(project_id, created_at DESC);
