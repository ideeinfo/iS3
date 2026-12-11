-- 1. 组织部门树表
CREATE TABLE IF NOT EXISTS organization_unit (
    org_id          TEXT PRIMARY KEY,
    parent_org_id   TEXT REFERENCES organization_unit(org_id) ON DELETE RESTRICT,
    name            TEXT NOT NULL,
    code            TEXT UNIQUE,
    sort_order      INTEGER NOT NULL DEFAULT 0,
    status          TEXT NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'disabled')),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- 默认种子组织（供存量账号挂载）
INSERT INTO organization_unit (org_id, parent_org_id, name, code, sort_order) VALUES
    ('ORG-ROOT', NULL, '同济大学城市数智试验平台', 'TONGJI-IS3', 0),
    ('ORG-DATA', 'ORG-ROOT', '工程与数据管理部', 'DATA-ENG', 10),
    ('ORG-IOT',  'ORG-ROOT', '物联接入与监测部', 'IOT-OPS', 20),
    ('ORG-DUTY', 'ORG-ROOT', '防灾值守与签发中心', 'DUTY-CENTER', 30)
ON CONFLICT (org_id) DO NOTHING;

-- 2. user_account 扩展企业属性与平台管理员标识
ALTER TABLE user_account
    ADD COLUMN IF NOT EXISTS is_platform_admin BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN IF NOT EXISTS org_id            TEXT REFERENCES organization_unit(org_id) ON DELETE SET NULL,
    ADD COLUMN IF NOT EXISTS email             TEXT,
    ADD COLUMN IF NOT EXISTS created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    ADD COLUMN IF NOT EXISTS updated_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    ADD COLUMN IF NOT EXISTS last_login_at     TIMESTAMPTZ;

-- 赋予既有系统集成主账号平台超级管理员权限
UPDATE user_account
   SET is_platform_admin = true, org_id = COALESCE(org_id, 'ORG-ROOT')
 WHERE account_id = 'POC-INTEGRATOR' AND principal_type = 'human';

-- 3. user_account_project 增加工程级细粒度岗位集合（NULL 表示回退使用 user_account.allowed_roles_json）
ALTER TABLE user_account_project
    ADD COLUMN IF NOT EXISTS project_roles_json JSONB,
    ADD COLUMN IF NOT EXISTS updated_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    ADD COLUMN IF NOT EXISTS updated_by         TEXT;

ALTER TABLE user_account_project
    DROP CONSTRAINT IF EXISTS user_account_project_roles_sod_check;

ALTER TABLE user_account_project
    ADD CONSTRAINT user_account_project_roles_sod_check CHECK (
        project_roles_json IS NULL OR (
            project_roles_json <@ '["project_admin","iot_engineer","operator","authorizer","viewer","adapter","worker","config_assistant"]'::jsonb
            AND jsonb_typeof(project_roles_json) = 'array'
            AND project_roles_json <> '[]'::jsonb
            AND NOT (project_roles_json ?& ARRAY['operator', 'authorizer'])
        )
    );

-- 4. 机器 / 协议网关 / AI 智能体长期访问令牌
CREATE TABLE IF NOT EXISTS service_access_token (
    token_id            TEXT PRIMARY KEY,
    name                TEXT NOT NULL,
    account_id          TEXT NOT NULL REFERENCES user_account(account_id) ON DELETE CASCADE,
    role_name           TEXT NOT NULL CHECK (role_name IN ('iot_ingest_bot', 'ai_assistant', 'project_admin', 'iot_engineer', 'viewer')),
    token_prefix        TEXT NOT NULL,
    token_sha256        TEXT NOT NULL UNIQUE,
    project_scope_json  JSONB NOT NULL DEFAULT '[]'::jsonb,
    expires_at          TIMESTAMPTZ,
    revoked_at          TIMESTAMPTZ,
    revoked_by          TEXT,
    last_used_at        TIMESTAMPTZ,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_by          TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_service_access_token_account ON service_access_token(account_id);

-- 5. 企业 OIDC 单点登录配置表（单活配置行 id = 'default'）
CREATE TABLE IF NOT EXISTS sso_oidc_config (
    config_id           TEXT PRIMARY KEY DEFAULT 'default',
    enabled             BOOLEAN NOT NULL DEFAULT false,
    provider_name       TEXT NOT NULL DEFAULT 'Corporate OIDC',
    issuer_url          TEXT,
    client_id           TEXT,
    client_secret_enc   TEXT,
    client_secret_mask  TEXT,
    scopes              TEXT NOT NULL DEFAULT 'openid profile email',
    role_claim_path     TEXT NOT NULL DEFAULT 'groups',
    default_role        TEXT NOT NULL DEFAULT 'viewer',
    auto_provision      BOOLEAN NOT NULL DEFAULT false,
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_by          TEXT
);

INSERT INTO sso_oidc_config (config_id) VALUES ('default') ON CONFLICT (config_id) DO NOTHING;

-- 6. project 增加状态、描述、保护锁与归档审计字段
ALTER TABLE project
    ADD COLUMN IF NOT EXISTS status       TEXT NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'archived')),
    ADD COLUMN IF NOT EXISTS description  TEXT,
    ADD COLUMN IF NOT EXISTS is_protected BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN IF NOT EXISTS archived_at  TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS archived_by  TEXT;

-- 锁定三个官方示范工程，禁止误归档或删除
UPDATE project
   SET is_protected = true
 WHERE project_id IN ('PRJ-SHATIN', 'PRJ-BRIDGE', 'PRJ-SIPING');

-- 7. facility（工程对象台账）增加描述与软删除停用字段
ALTER TABLE facility
    ADD COLUMN IF NOT EXISTS description  TEXT,
    ADD COLUMN IF NOT EXISTS archived_at  TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS archived_by  TEXT;

CREATE INDEX IF NOT EXISTS idx_facility_project_archived ON facility(project_id, archived_at);

-- 8. 项目文件虚拟目录表与 asset_version 生命周期扩展
CREATE TABLE IF NOT EXISTS asset_folder (
    project_id   TEXT NOT NULL REFERENCES project(project_id) ON DELETE CASCADE,
    folder_path  TEXT NOT NULL,
    display_name TEXT NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_by   TEXT,
    PRIMARY KEY (project_id, folder_path)
);

ALTER TABLE asset_version
    ADD COLUMN IF NOT EXISTS folder_path  TEXT NOT NULL DEFAULT '/',
    ADD COLUMN IF NOT EXISTS tags_json    JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN IF NOT EXISTS deleted_at   TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS deleted_by   TEXT;

CREATE INDEX IF NOT EXISTS idx_asset_version_project_folder ON asset_version(project_id, folder_path, deleted_at);

-- 现有空间基准与工程对象沿用原表。新增字段允许存量记录直接读取。
ALTER TABLE project_spatial
    ADD COLUMN IF NOT EXISTS origin_alt DOUBLE PRECISION,
    ADD COLUMN IF NOT EXISTS default_radius_m DOUBLE PRECISION;
ALTER TABLE facility
    ADD COLUMN IF NOT EXISTS metadata_json JSONB NOT NULL DEFAULT '{}'::jsonb;

CREATE UNIQUE INDEX IF NOT EXISTS idx_org_sibling_name
    ON organization_unit (COALESCE(parent_org_id, ''), lower(name));
