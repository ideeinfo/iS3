-- V10: 支持全平台新建项目/通用预案库，并在测试/本机环境允许 admin (POC-INTEGRATOR) 一键切换值守岗（仍严禁自审签发岗 authorizer）。UTF-8。

UPDATE user_account
SET allowed_roles_json = '["integrator","data","iot","adapter","research","duty","field","viewer"]'
WHERE account_id = 'POC-INTEGRATOR';

ALTER TABLE project
    ADD COLUMN IF NOT EXISTS name_en TEXT,
    ADD COLUMN IF NOT EXISTS case_id TEXT NOT NULL DEFAULT 'default',
    ADD COLUMN IF NOT EXISTS vertical_datum TEXT NOT NULL DEFAULT 'LOCAL-Z',
    ADD COLUMN IF NOT EXISTS cell_size_m DOUBLE PRECISION;

UPDATE project
SET name_en = 'Hong Kong Sha Tin Flood Protection Demonstration',
    case_id = 'water',
    vertical_datum = 'DEMO-Z',
    cell_size_m = 5.0
WHERE project_id = 'PRJ-SHATIN';

UPDATE project
SET name_en = 'Urban Bridge Structural Health Monitoring',
    case_id = 'bridge',
    vertical_datum = 'LOCAL-Z',
    cell_size_m = NULL
WHERE project_id = 'PRJ-BRIDGE';

UPDATE project
SET name_en = 'Tongji Siping Campus Building Energy',
    case_id = 'energy',
    vertical_datum = 'LOCAL-Z',
    cell_size_m = NULL
WHERE project_id = 'PRJ-SIPING';

CREATE TABLE IF NOT EXISTS emergency_plan (
    project_id TEXT NOT NULL REFERENCES project,
    plan_id TEXT NOT NULL,
    version TEXT NOT NULL,
    hazard TEXT NOT NULL,
    object_id TEXT NOT NULL,
    clause TEXT NOT NULL,
    condition_text TEXT NOT NULL,
    source_name TEXT NOT NULL,
    body_text TEXT NOT NULL,
    valid_from TEXT NOT NULL,
    valid_until TEXT NOT NULL,
    PRIMARY KEY (project_id, plan_id, version)
);
