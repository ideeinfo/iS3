-- 会话表只存摘要。测试账号凭证由本地环境初始化。
CREATE TABLE user_account (
 account_id TEXT PRIMARY KEY,
 username TEXT NOT NULL UNIQUE,
 display_name TEXT NOT NULL,
 org_unit TEXT NOT NULL,
 password_hash TEXT,
 sso_subject TEXT UNIQUE,
 default_role TEXT NOT NULL CHECK(default_role IN ('data','iot','research','duty','authorizer','field','viewer','worker','adapter','integrator','config_assistant')),
 allowed_roles_json TEXT NOT NULL,
 status TEXT NOT NULL CHECK(status IN ('active','disabled')),
 is_test_account BOOLEAN NOT NULL DEFAULT FALSE
);

CREATE TABLE user_account_project (
 account_id TEXT NOT NULL REFERENCES user_account ON DELETE CASCADE,
 project_id TEXT NOT NULL REFERENCES project ON DELETE CASCADE,
 PRIMARY KEY(account_id, project_id)
);

CREATE TABLE auth_session (
 token_hash TEXT PRIMARY KEY,
 account_id TEXT NOT NULL,
 project_id TEXT NOT NULL,
 role_name TEXT NOT NULL CHECK(role_name IN ('data','iot','research','duty','authorizer','field','viewer','worker','adapter','integrator','config_assistant')),
 expires_at TIMESTAMPTZ NOT NULL,
 FOREIGN KEY(account_id, project_id) REFERENCES user_account_project ON DELETE CASCADE
);

CREATE INDEX auth_session_expires ON auth_session (expires_at);
CREATE INDEX auth_session_account_project ON auth_session (account_id, project_id);

CREATE TABLE auth_mock_sso_use (
 proof_nonce TEXT PRIMARY KEY,
 expires_at TIMESTAMPTZ NOT NULL
);

INSERT INTO user_account
 (account_id, username, display_name, org_unit, sso_subject, default_role, allowed_roles_json, status, is_test_account)
VALUES
 ('POC-INTEGRATOR', 'wd.zhang@tongji.edu.cn', '张卫东', '平台集成组', 'poc-integrator', 'integrator', '["integrator","data","iot","adapter","research","field","viewer"]', 'active', TRUE),
 ('POC-DATA', 'lin.data@is3.test', '林数管', '数据管理组', 'poc-data', 'data', '["data","viewer"]', 'active', TRUE),
 ('POC-IOT', 'qian.iot@is3.test', '钱物联', '物联接入组', 'poc-iot', 'iot', '["iot","viewer"]', 'active', TRUE),
 ('POC-RESEARCH', 'zhou.research@is3.test', '周研算', '专业分析组', 'poc-research', 'research', '["research","viewer"]', 'active', TRUE),
 ('POC-DUTY', 'chen.duty@is3.test', '陈值守', '监测研判组', 'poc-duty', 'duty', '["duty","viewer"]', 'active', TRUE),
 ('POC-AUTHORIZER', 'wang.authorizer@is3.test', '王签发', '预警签发组', 'poc-authorizer', 'authorizer', '["authorizer","viewer"]', 'active', TRUE),
 ('POC-FIELD', 'sun.field@is3.test', '孙现场', '现场巡查组', 'poc-field', 'field', '["field","viewer"]', 'active', TRUE),
 ('POC-VIEWER', 'lu.viewer@is3.test', '陆巡检', '工程巡检组', 'poc-viewer', 'viewer', '["viewer"]', 'active', TRUE),
 ('POC-WORKER', 'wu.worker@is3.test', '吴调度', '任务调度组', 'poc-worker', 'worker', '["worker","viewer"]', 'active', TRUE),
 ('POC-ADAPTER', 'zheng.adapter@is3.test', '郑联调', '专业接入组', 'poc-adapter', 'adapter', '["adapter","viewer"]', 'active', TRUE),
 ('POC-ASSISTANT', 'he.assistant@is3.test', '何助理', '配置支持组', 'poc-assistant', 'config_assistant', '["config_assistant"]', 'active', TRUE);

INSERT INTO user_account_project (account_id, project_id)
SELECT account.account_id, project.project_id
FROM user_account account CROSS JOIN project
WHERE account.is_test_account
  AND project.project_id IN ('PRJ-SHATIN','PRJ-BRIDGE','PRJ-SIPING');
