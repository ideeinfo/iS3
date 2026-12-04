CREATE TABLE offline_package (
    project_id TEXT NOT NULL REFERENCES project,
    package_id TEXT NOT NULL,
    origin_node TEXT NOT NULL,
    issued_by TEXT NOT NULL,
    valid_until TIMESTAMPTZ NOT NULL,
    package_json TEXT NOT NULL,
    PRIMARY KEY (project_id, package_id)
);

CREATE INDEX offline_package_origin ON offline_package (project_id, origin_node, valid_until);

CREATE TABLE offline_sync_file (
    project_id TEXT NOT NULL,
    batch_id TEXT NOT NULL,
    asset_id TEXT NOT NULL,
    asset_ver TEXT NOT NULL,
    byte_size BIGINT NOT NULL CHECK (byte_size >= 0),
    sha256 TEXT NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    media_type TEXT NOT NULL,
    storage_key TEXT,
    PRIMARY KEY (project_id, batch_id, asset_id, asset_ver),
    FOREIGN KEY (project_id, batch_id) REFERENCES sync_batch (project_id, batch_id)
);
