-- 模型配准固定到一个资产版本。场景发布时引用该版本并保存独立的姿态副本。
CREATE TABLE spatial_model_registration (
    project_id TEXT NOT NULL,
    asset_id TEXT NOT NULL,
    version TEXT NOT NULL,
    revision BIGINT NOT NULL CHECK (revision > 0),
    anchor_json JSONB NOT NULL CHECK (jsonb_typeof(anchor_json) = 'object'),
    matrix_json JSONB NOT NULL CHECK (jsonb_typeof(matrix_json) = 'array' AND jsonb_array_length(matrix_json) = 16),
    updated_by TEXT NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (project_id, asset_id, version),
    FOREIGN KEY (project_id, asset_id, version) REFERENCES asset_version(project_id, asset_id, version) ON DELETE CASCADE
);

CREATE SEQUENCE spatial_scene_publication_seq;
