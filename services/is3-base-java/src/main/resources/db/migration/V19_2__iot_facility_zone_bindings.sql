CREATE TABLE iot_facility_zone_binding_set (
    project_id TEXT NOT NULL,
    facility_id TEXT NOT NULL,
    asset_id TEXT NOT NULL,
    asset_version TEXT NOT NULL,
    revision BIGINT NOT NULL CHECK (revision > 0),
    links JSONB NOT NULL CHECK (jsonb_typeof(links) = 'array' AND jsonb_array_length(links) <= 64),
    PRIMARY KEY (project_id, facility_id, asset_id, asset_version),
    FOREIGN KEY (project_id, facility_id) REFERENCES facility(project_id, object_id),
    FOREIGN KEY (project_id, asset_id, asset_version) REFERENCES asset_version(project_id, asset_id, version)
);
