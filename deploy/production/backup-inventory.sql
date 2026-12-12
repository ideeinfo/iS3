WITH refs AS (
  SELECT storage_key, lower(sha256) AS sha256 FROM asset_version
  UNION ALL SELECT storage_key, lower(sha256) FROM asset_bundle_entry
  UNION ALL SELECT storage_key, lower(sha256) FROM offline_sync_file WHERE storage_key IS NOT NULL
), verified AS (
  -- 同一存储键不允许对应不同摘要。空键会使 jsonb_object_agg 拒绝生成不可信清单。
  SELECT storage_key, CASE WHEN count(DISTINCT sha256)=1 THEN split_part(storage_key, ':', 1) END AS scheme,
         min(sha256) AS sha256
  FROM refs GROUP BY storage_key
)
SELECT jsonb_build_object(
  'inventoryVersion', 2,
  'references', (SELECT count(*) FROM refs),
  'library', (SELECT COALESCE(jsonb_object_agg(CASE WHEN scheme IS NOT NULL THEN storage_key END, sha256), '{}') FROM verified WHERE storage_key LIKE 'official:%' OR storage_key LIKE 'sample:%'),
  'flyway', (SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1),
  'extensions', (SELECT jsonb_object_agg(extname, extversion) FROM pg_extension),
  'projects', (SELECT count(*) FROM project),
  'objects', (SELECT count(*) FROM facility),
  'assetVersions', (SELECT count(*) FROM asset_version),
  's3', (SELECT COALESCE(jsonb_object_agg(CASE WHEN scheme IS NOT NULL THEN substr(storage_key,4) END, sha256), '{}') FROM verified WHERE storage_key LIKE 's3:%'),
  'uploads', (SELECT COALESCE(jsonb_object_agg(CASE WHEN scheme IS NOT NULL THEN substr(storage_key,8) END, sha256), '{}') FROM verified WHERE storage_key LIKE 'upload:%')
);
