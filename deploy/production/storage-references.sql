-- 与 pg_dump 使用同一快照。回收站、历史版本和已归档工程也必须计入。
WITH refs AS (
    SELECT a.storage_key, lower(a.sha256) AS sha, a.byte_size,
           CASE WHEN a.deleted_at IS NOT NULL THEN 'trash'
                WHEN EXISTS (
                    SELECT 1 FROM project_setup_publication p
                    WHERE (p.project_id,p.asset_id,p.version) = (a.project_id,a.asset_id,a.version)
                      AND NOT EXISTS (SELECT 1 FROM project_setup_head h
                          WHERE (h.project_id,h.generation) = (p.project_id,p.generation))
                ) THEN 'publishedHistory'
                ELSE 'asset' END AS kind
    FROM asset_version a
    UNION ALL SELECT storage_key, lower(sha256), byte_size, 'bundle' FROM asset_bundle_entry
    UNION ALL SELECT storage_key, lower(sha256), byte_size, 'offline' FROM offline_sync_file WHERE storage_key IS NOT NULL
)
SELECT jsonb_build_object(
    'references', (SELECT count(*) FROM refs),
    'byKind', (SELECT jsonb_object_agg(kind, n) FROM (SELECT kind, count(*) n FROM refs GROUP BY kind) r),
    'unknown', (SELECT count(*) FROM refs WHERE storage_key !~ '^(s3|upload|sample|official):.+$'),
    's3', (SELECT coalesce(jsonb_agg(jsonb_build_array(substr(storage_key,4),sha,byte_size,kind)), '[]')
           FROM refs WHERE storage_key LIKE 's3:%'),
    'pending', (SELECT coalesce(jsonb_agg(jsonb_build_array(project_id,asset_id,version)), '[]')
                FROM upload_session WHERE state IN ('open','committing')),
    'sessionObjects', (SELECT coalesce(jsonb_agg(DISTINCT substr(f.storage_key,4)), '[]')
                       FROM upload_session_file f JOIN upload_session s USING (session_id)
                       WHERE s.state IN ('open','committing','committed') AND f.storage_key LIKE 's3:%'),
    'offlinePending', (SELECT coalesce(jsonb_agg(jsonb_build_array(project_id,sha256)), '[]')
                       FROM offline_sync_file WHERE storage_key IS NULL)
);
