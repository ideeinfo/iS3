-- 工程配置按场景、运行和业务域保存。PROJECT-SETUP 文件作为历史导入和导出快照。
CREATE TABLE project_configuration_revision (
    project_id TEXT NOT NULL REFERENCES project(project_id),
    version TEXT NOT NULL,
    has_runs BOOLEAN NOT NULL,
    has_workflows BOOLEAN NOT NULL,
    PRIMARY KEY (project_id, version)
);

CREATE TABLE project_scene_configuration (
    project_id TEXT NOT NULL,
    version TEXT NOT NULL,
    settings_json JSONB NOT NULL CHECK (jsonb_typeof(settings_json) = 'object'),
    has_model_layers BOOLEAN NOT NULL,
    has_color_rules BOOLEAN NOT NULL,
    PRIMARY KEY (project_id, version),
    FOREIGN KEY (project_id, version) REFERENCES project_configuration_revision ON DELETE CASCADE
);

CREATE TABLE project_scene_model_layer (
    project_id TEXT NOT NULL,
    version TEXT NOT NULL,
    sort_order INTEGER NOT NULL CHECK (sort_order >= 0),
    definition_json JSONB NOT NULL,
    PRIMARY KEY (project_id, version, sort_order),
    FOREIGN KEY (project_id, version) REFERENCES project_scene_configuration ON DELETE CASCADE
);

CREATE TABLE project_scene_color_rule (
    project_id TEXT NOT NULL,
    version TEXT NOT NULL,
    sort_order INTEGER NOT NULL CHECK (sort_order >= 0),
    definition_json JSONB NOT NULL,
    PRIMARY KEY (project_id, version, sort_order),
    FOREIGN KEY (project_id, version) REFERENCES project_scene_configuration ON DELETE CASCADE
);

CREATE TABLE project_run_configuration (
    project_id TEXT NOT NULL,
    version TEXT NOT NULL,
    sort_order INTEGER NOT NULL CHECK (sort_order >= 0),
    definition_json JSONB NOT NULL,
    PRIMARY KEY (project_id, version, sort_order),
    FOREIGN KEY (project_id, version) REFERENCES project_configuration_revision ON DELETE CASCADE
);

CREATE TABLE project_workflow_configuration (
    project_id TEXT NOT NULL,
    version TEXT NOT NULL,
    workflow_key TEXT NOT NULL,
    definition_json JSONB NOT NULL,
    PRIMARY KEY (project_id, version, workflow_key),
    FOREIGN KEY (project_id, version) REFERENCES project_configuration_revision ON DELETE CASCADE
);

CREATE TABLE project_configuration_section (
    project_id TEXT NOT NULL,
    version TEXT NOT NULL,
    section_key TEXT NOT NULL,
    definition_json JSONB NOT NULL,
    PRIMARY KEY (project_id, version, section_key),
    FOREIGN KEY (project_id, version) REFERENCES project_configuration_revision ON DELETE CASCADE
);

-- 与已发布快照保持同形投影，兼容旧工程和现有消费者。空数组和未配置项分别保留。
CREATE VIEW project_configuration_view AS
SELECT r.project_id, r.version,
    COALESCE((
        SELECT jsonb_object_agg(x.section_key, x.definition_json)
        FROM project_configuration_section x
        WHERE x.project_id = r.project_id AND x.version = r.version
    ), '{}'::jsonb)
    || CASE WHEN s.project_id IS NULL THEN '{}'::jsonb ELSE jsonb_build_object('profile',
        s.settings_json
        || CASE WHEN s.has_model_layers THEN jsonb_build_object('modelLayers', COALESCE((
            SELECT jsonb_agg(l.definition_json ORDER BY l.sort_order)
            FROM project_scene_model_layer l
            WHERE l.project_id = r.project_id AND l.version = r.version
        ), '[]'::jsonb)) ELSE '{}'::jsonb END
        || CASE WHEN s.has_color_rules THEN jsonb_build_object('colorRules', COALESCE((
            SELECT jsonb_agg(c.definition_json ORDER BY c.sort_order)
            FROM project_scene_color_rule c
            WHERE c.project_id = r.project_id AND c.version = r.version
        ), '[]'::jsonb)) ELSE '{}'::jsonb END
    ) END
    || CASE WHEN r.has_runs THEN jsonb_build_object('runs', COALESCE((
        SELECT jsonb_agg(t.definition_json ORDER BY t.sort_order)
        FROM project_run_configuration t
        WHERE t.project_id = r.project_id AND t.version = r.version
    ), '[]'::jsonb)) ELSE '{}'::jsonb END
    || CASE WHEN r.has_workflows THEN jsonb_build_object('workflows', COALESCE((
        SELECT jsonb_object_agg(w.workflow_key, w.definition_json)
        FROM project_workflow_configuration w
        WHERE w.project_id = r.project_id AND w.version = r.version
    ), '{}'::jsonb)) ELSE '{}'::jsonb END AS configuration_json
FROM project_configuration_revision r
LEFT JOIN project_scene_configuration s USING (project_id, version);
