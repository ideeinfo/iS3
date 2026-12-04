ALTER TABLE user_account ADD COLUMN login_alias TEXT UNIQUE
 CHECK(login_alias=lower(login_alias) AND length(login_alias) BETWEEN 1 AND 32);

-- 短用户名只关联已有试用账号，保留原账号标识和授权。
UPDATE user_account AS account
SET login_alias = seed.alias
FROM (VALUES
    ('POC-INTEGRATOR', 'admin'),
    ('POC-DATA', 'data'),
    ('POC-IOT', 'iot'),
    ('POC-RESEARCH', 'research'),
    ('POC-DUTY', 'duty'),
    ('POC-AUTHORIZER', 'authorizer'),
    ('POC-FIELD', 'field'),
    ('POC-VIEWER', 'viewer'),
    ('POC-WORKER', 'worker'),
    ('POC-ADAPTER', 'adapter'),
    ('POC-ASSISTANT', 'assistant')
) AS seed(account_id, alias)
WHERE account.account_id = seed.account_id AND account.is_test_account
AND NOT EXISTS (
    SELECT 1 FROM user_account AS existing
    WHERE lower(existing.username) = seed.alias AND existing.account_id <> account.account_id
);
