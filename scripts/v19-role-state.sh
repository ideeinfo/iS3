#!/usr/bin/env bash
set -euo pipefail
umask 077

if [[ $# != 3 || ( $1 != snapshot && $1 != restore ) ]]; then
  printf '%s\n' 'Usage: v19-role-state.sh {snapshot|restore} POSTGRES_CONTAINER SNAPSHOT.csv' >&2
  exit 2
fi
action=$1
db=$2
state=$3
psql() { docker exec -i "$db" psql -Xq -v ON_ERROR_STOP=1 -U is3 -d is3_poc "$@"; }

if [[ $action == snapshot ]]; then
  set -o noclobber
  psql > "$state" <<'SQL'
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
DO $check$
BEGIN
    IF (SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL
        ORDER BY installed_rank DESC LIMIT 1) IS DISTINCT FROM '18' THEN
        RAISE EXCEPTION 'The role snapshot requires Flyway V18';
    END IF;
END
$check$;
COPY (
    SELECT jsonb_build_object(
        'accounts', (SELECT jsonb_agg(to_jsonb(a) ORDER BY a.account_id) FROM (
            SELECT account_id, default_role, allowed_roles_json, password_hash, sso_subject FROM user_account
        ) a),
        'grants', (SELECT coalesce(jsonb_agg(to_jsonb(p) ORDER BY p.project_id,p.principal,p.role_name), '[]') FROM principal_role p)
    )
) TO STDOUT WITH (FORMAT csv);
COMMIT;
SQL
  exit
fi

[[ -s "$state" ]] || { printf '%s\n' 'Missing V18 role snapshot' >&2; exit 1; }
# Stop the application before restoring. Browser sessions are issued again after rollback.
{
  cat <<'SQL'
BEGIN;
LOCK TABLE flyway_schema_history, user_account, auth_session, principal_role IN ACCESS EXCLUSIVE MODE;
CREATE TEMP TABLE v18_snapshot (state JSONB NOT NULL) ON COMMIT DROP;
COPY v18_snapshot FROM STDIN WITH (FORMAT csv);
SQL
  cat -- "$state"
  cat <<'SQL'
\.
DO $check$
BEGIN
    IF (SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL
        ORDER BY installed_rank DESC LIMIT 1) IS DISTINCT FROM '19' THEN
        RAISE EXCEPTION 'The role rollback requires Flyway V19';
    END IF;
    IF (SELECT count(*) FROM v18_snapshot) <> 1 OR EXISTS (
        SELECT 1 FROM user_account FULL JOIN (
            SELECT account->>'account_id' AS account_id
            FROM v18_snapshot, jsonb_array_elements(state->'accounts') AS a(account)
        ) old_accounts USING (account_id)
        WHERE user_account.account_id IS NULL OR old_accounts.account_id IS NULL
    ) THEN
        RAISE EXCEPTION 'The current account IDs differ from the V18 role snapshot';
    END IF;
END
$check$;

DELETE FROM auth_session;
ALTER TABLE auth_session DROP CONSTRAINT auth_session_role_name_check;
ALTER TABLE auth_session ADD CHECK (role_name IN
    ('data','iot','research','duty','authorizer','field','viewer','worker','adapter','integrator','config_assistant'));

ALTER TABLE user_account DROP CONSTRAINT user_account_principal_roles_check;
ALTER TABLE user_account DROP COLUMN principal_type;
UPDATE user_account a SET default_role=old.default_role, allowed_roles_json=old.allowed_roles_json,
    password_hash=old.password_hash, sso_subject=old.sso_subject
FROM v18_snapshot, jsonb_to_recordset(state->'accounts') AS old(
    account_id TEXT, default_role TEXT, allowed_roles_json TEXT, password_hash TEXT, sso_subject TEXT)
WHERE old.account_id=a.account_id;
ALTER TABLE user_account ADD CHECK (default_role IN
    ('data','iot','research','duty','authorizer','field','viewer','worker','adapter','integrator','config_assistant'));

ALTER TABLE principal_role DROP CONSTRAINT principal_role_role_name_check;
DELETE FROM principal_role;
INSERT INTO principal_role
SELECT old.* FROM v18_snapshot, jsonb_populate_recordset(NULL::principal_role,state->'grants') old;
ALTER TABLE principal_role ADD CHECK (role_name IN
    ('data','iot','research','duty','authorizer','field','viewer','worker','adapter','integrator','config_assistant'));
DELETE FROM flyway_schema_history WHERE version='19' AND success;
COMMIT;
SQL
} | psql
