CREATE TABLE upload_session (
    session_id TEXT PRIMARY KEY,
    project_id TEXT NOT NULL REFERENCES project(project_id),
    asset_id TEXT NOT NULL,
    version TEXT NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('generic', 'gltf_bundle', 'tileset_3d', 'dem_geotiff', 'ortho_geotiff', 'fbx_bundle')),
    scope TEXT NOT NULL CHECK (scope IN ('shared', 'project', 'private')),
    entry_path TEXT,
    chunk_size INTEGER NOT NULL CHECK (chunk_size >= 65536 AND chunk_size <= 16777216),
    total_files INTEGER NOT NULL CHECK (total_files >= 0 AND total_files <= 2000),
    total_bytes BIGINT NOT NULL CHECK (total_bytes >= 0),
    state TEXT NOT NULL CHECK (state IN ('open', 'committing', 'committed', 'aborted', 'expired')),
    created_by TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at TIMESTAMPTZ NOT NULL,
    metadata_json JSONB NOT NULL DEFAULT '{}'::jsonb
);

CREATE INDEX idx_upload_session_project_state ON upload_session(project_id, state);
CREATE INDEX idx_upload_session_expires ON upload_session(expires_at) WHERE state = 'open';

CREATE TABLE upload_session_file (
    session_id TEXT NOT NULL REFERENCES upload_session(session_id) ON DELETE CASCADE,
    file_key TEXT NOT NULL,
    logical_path TEXT NOT NULL,
    display_name TEXT NOT NULL,
    media_type TEXT NOT NULL,
    byte_size BIGINT NOT NULL CHECK (byte_size >= 0),
    received_bytes BIGINT NOT NULL DEFAULT 0 CHECK (received_bytes >= 0),
    total_chunks INTEGER NOT NULL CHECK (total_chunks >= 0),
    uploaded_chunks_json JSONB NOT NULL DEFAULT '[]'::jsonb,
    sha256 TEXT,
    storage_key TEXT,
    state TEXT NOT NULL CHECK (state IN ('pending', 'uploading', 'uploaded', 'committed')),
    PRIMARY KEY (session_id, file_key),
    UNIQUE (session_id, logical_path)
);

CREATE TABLE asset_bundle_entry (
    project_id TEXT NOT NULL,
    asset_id TEXT NOT NULL,
    version TEXT NOT NULL,
    file_key TEXT NOT NULL,
    logical_path TEXT NOT NULL,
    display_name TEXT NOT NULL,
    media_type TEXT NOT NULL,
    byte_size BIGINT NOT NULL CHECK (byte_size >= 0),
    sha256 TEXT NOT NULL,
    storage_key TEXT NOT NULL,
    PRIMARY KEY (project_id, asset_id, version, file_key),
    FOREIGN KEY (project_id, asset_id, version) REFERENCES asset_version(project_id, asset_id, version) ON DELETE CASCADE
);

CREATE INDEX idx_asset_bundle_entry_lookup ON asset_bundle_entry(project_id, asset_id, version);
