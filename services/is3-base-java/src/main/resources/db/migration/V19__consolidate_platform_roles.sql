-- 会话中的旧岗位已失效。项目成员与历史审计继续使用原账号 ID。
DELETE FROM auth_session;
ALTER TABLE auth_session DROP CONSTRAINT auth_session_role_name_check;
ALTER TABLE auth_session ADD CONSTRAINT auth_session_role_name_check
    CHECK (role_name IN ('project_admin','iot_engineer','operator','authorizer','viewer'));

ALTER TABLE user_account DROP CONSTRAINT user_account_default_role_check;
ALTER TABLE user_account ADD COLUMN principal_type TEXT NOT NULL DEFAULT 'human';

CREATE TEMP TABLE v19_role_map (old_role TEXT PRIMARY KEY, new_role TEXT NOT NULL) ON COMMIT DROP;
INSERT INTO v19_role_map VALUES
    ('integrator','project_admin'), ('data','project_admin'), ('iot','iot_engineer'),
    ('research','operator'), ('duty','operator'), ('field','operator'),
    ('authorizer','authorizer'), ('viewer','viewer'),
    ('adapter','adapter'), ('worker','worker'), ('config_assistant','config_assistant');

WITH classified AS (
    SELECT a.account_id, m.new_role, a.allowed_roles_json::jsonb AS old_grants,
        CASE
            WHEN a.default_role = 'config_assistant' OR a.allowed_roles_json::jsonb ? 'config_assistant' THEN 'agent'
            WHEN a.default_role IN ('adapter','worker') THEN 'service'
            ELSE 'human'
        END AS kind
    FROM user_account a JOIN v19_role_map m ON m.old_role = a.default_role
), mapped AS (
    SELECT c.account_id, c.kind,
        CASE WHEN c.kind = 'agent' THEN 'config_assistant' ELSE c.new_role END AS default_role,
        CASE c.kind
            WHEN 'agent' THEN jsonb_build_array('config_assistant')
            WHEN 'service' THEN jsonb_build_array(c.new_role)
            ELSE (
                SELECT jsonb_agg(g.role ORDER BY CASE WHEN g.role=c.new_role THEN 0 ELSE 1 END, g.role)
                FROM (
                    SELECT DISTINCT m.new_role AS role
                    FROM v19_role_map m
                    WHERE (c.old_grants ? m.old_role OR m.new_role = c.new_role)
                      AND m.new_role IN ('project_admin','iot_engineer','operator','authorizer','viewer')
                      AND (m.new_role <> 'operator' OR c.new_role <> 'authorizer')
                      AND (m.new_role <> 'authorizer' OR c.new_role = 'authorizer' OR (c.new_role <> 'operator' AND NOT EXISTS (
                          SELECT 1 FROM v19_role_map op WHERE op.new_role='operator' AND c.old_grants ? op.old_role
                      )))
                ) g
            )
        END AS grants
    FROM classified c
)
UPDATE user_account a SET
    principal_type = m.kind,
    default_role = m.default_role,
    allowed_roles_json = m.grants::text,
    password_hash = CASE WHEN m.kind='human' THEN a.password_hash END,
    sso_subject = CASE WHEN m.kind='human' THEN a.sso_subject END
FROM mapped m WHERE a.account_id = m.account_id;

ALTER TABLE user_account ADD CONSTRAINT user_account_principal_type_check
    CHECK (principal_type IN ('human','service','agent'));
ALTER TABLE user_account ADD CONSTRAINT user_account_principal_roles_check
    CHECK (
        jsonb_typeof(allowed_roles_json::jsonb)='array' AND
        CASE principal_type
            WHEN 'human' THEN
                default_role IN ('project_admin','iot_engineer','operator','authorizer','viewer')
                AND allowed_roles_json::jsonb <@ '["project_admin","iot_engineer","operator","authorizer","viewer"]'::jsonb
                AND allowed_roles_json::jsonb ? default_role
                AND NOT (allowed_roles_json::jsonb ?& ARRAY['operator','authorizer'])
            WHEN 'service' THEN
                default_role IN ('adapter','worker')
                AND allowed_roles_json::jsonb = jsonb_build_array(default_role)
                AND password_hash IS NULL AND sso_subject IS NULL
            WHEN 'agent' THEN
                default_role = 'config_assistant'
                AND allowed_roles_json::jsonb = jsonb_build_array(default_role)
                AND password_hash IS NULL AND sso_subject IS NULL
            ELSE FALSE
        END
    );

ALTER TABLE principal_role DROP CONSTRAINT principal_role_role_name_check;
WITH obsolete AS (
    DELETE FROM principal_role p USING v19_role_map m
    WHERE p.role_name=m.old_role AND m.old_role<>m.new_role
    RETURNING p.project_id,p.principal,m.new_role,p.granted_at
)
INSERT INTO principal_role (project_id,principal,role_name,granted_at)
SELECT project_id,principal,new_role,MIN(granted_at) FROM obsolete GROUP BY project_id,principal,new_role
ON CONFLICT (project_id,principal,role_name)
    DO UPDATE SET granted_at=LEAST(principal_role.granted_at,EXCLUDED.granted_at);
ALTER TABLE principal_role ADD CONSTRAINT principal_role_role_name_check
    CHECK (role_name IN ('project_admin','iot_engineer','operator','authorizer','viewer','adapter','worker','config_assistant'));
