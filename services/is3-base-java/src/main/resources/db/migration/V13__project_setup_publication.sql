-- Preserve the existing entry order as project data when upgrading v1 installations.
ALTER TABLE project ADD COLUMN entry_order INTEGER NOT NULL DEFAULT 100;
UPDATE project SET entry_order = 10 WHERE project_id = 'PRJ-SHATIN';
UPDATE project SET entry_order = 20 WHERE project_id = 'PRJ-BRIDGE';
UPDATE project SET entry_order = 30 WHERE project_id = 'PRJ-SIPING';

CREATE TABLE project_setup_head (
    project_id TEXT PRIMARY KEY REFERENCES project,
    asset_id TEXT NOT NULL,
    version TEXT NOT NULL,
    generation BIGINT NOT NULL CHECK (generation > 0),
    FOREIGN KEY (project_id, asset_id, version) REFERENCES asset_version (project_id, asset_id, version)
);
CREATE TABLE project_setup_publication (
    project_id TEXT NOT NULL REFERENCES project,
    generation BIGINT NOT NULL,
    asset_id TEXT NOT NULL,
    version TEXT NOT NULL,
    author TEXT NOT NULL,
    published_at TEXT NOT NULL,
    PRIMARY KEY (project_id, generation),
    FOREIGN KEY (project_id, asset_id, version) REFERENCES asset_version (project_id, asset_id, version)
);

-- Instantiate the former implicit v1 only for configuration files present at upgrade.
INSERT INTO project_setup_head (project_id, asset_id, version, generation)
SELECT project_id, asset_id, version, 1 FROM asset_version WHERE asset_id='PROJECT-SETUP' AND version='1';
INSERT INTO project_setup_publication (project_id, generation, asset_id, version, author, published_at)
SELECT project_id, generation, asset_id, version, 'migration:v1', to_char(CURRENT_TIMESTAMP AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"') FROM project_setup_head;
