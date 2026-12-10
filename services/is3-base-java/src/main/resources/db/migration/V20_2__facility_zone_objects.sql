CREATE TABLE facility_zone_profile (
    project_id TEXT NOT NULL,
    object_id TEXT NOT NULL,
    crs TEXT NOT NULL,
    vertical_datum TEXT,
    boundary_source TEXT NOT NULL CHECK (boundary_source IN ('simulation', 'survey', 'manual', 'model_feature')),
    source_asset_id TEXT,
    source_asset_version TEXT,
    source_feature_id TEXT,
    area_m2 DOUBLE PRECISION CHECK (area_m2 IS NULL OR area_m2 >= 0),
    geometry_json JSONB NOT NULL,
    revision BIGINT NOT NULL CHECK (revision > 0),
    updated_by TEXT NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (project_id, object_id),
    FOREIGN KEY (project_id, object_id) REFERENCES facility(project_id, object_id),
    FOREIGN KEY (project_id, source_asset_id, source_asset_version) REFERENCES asset_version(project_id, asset_id, version)
);

CREATE TABLE facility_zone_result_mapping (
    project_id TEXT NOT NULL,
    facility_id TEXT NOT NULL,
    asset_id TEXT NOT NULL,
    asset_version TEXT NOT NULL,
    source_kind TEXT NOT NULL,
    unit TEXT NOT NULL,
    revision BIGINT NOT NULL CHECK (revision > 0),
    mappings_json JSONB NOT NULL CHECK (jsonb_typeof(mappings_json) = 'array' AND jsonb_array_length(mappings_json) <= 64),
    migration_basis TEXT,
    published_by TEXT NOT NULL,
    published_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (project_id, facility_id, asset_id, asset_version),
    FOREIGN KEY (project_id, facility_id) REFERENCES facility(project_id, object_id),
    FOREIGN KEY (project_id, asset_id, asset_version) REFERENCES asset_version(project_id, asset_id, version)
);
