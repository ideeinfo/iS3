CREATE TABLE IF NOT EXISTS project_setup_draft (
    project_id VARCHAR(64) PRIMARY KEY REFERENCES project(project_id) ON DELETE CASCADE,
    base_generation BIGINT NOT NULL DEFAULT 0,
    revision_version VARCHAR(64) NOT NULL DEFAULT '',
    draft_json TEXT NOT NULL,
    updated_by VARCHAR(128) NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
