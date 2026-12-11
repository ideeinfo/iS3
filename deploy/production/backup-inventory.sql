SELECT jsonb_build_object(
  'flyway', (SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1),
  'extensions', (SELECT jsonb_object_agg(extname, extversion) FROM pg_extension),
  'projects', (SELECT count(*) FROM project),
  'objects', (SELECT count(*) FROM facility),
  'assetVersions', (SELECT count(*) FROM asset_version),
  's3', (SELECT COALESCE(jsonb_object_agg(substr(storage_key,4), sha256), '{}') FROM asset_version WHERE storage_key LIKE 's3:%'),
  'uploads', (SELECT COALESCE(jsonb_object_agg(substr(storage_key,8), sha256), '{}') FROM asset_version WHERE storage_key LIKE 'upload:%')
);
