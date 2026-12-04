-- 已有孪生组继续使用自己的快照。历史模型优先按登记审计的时间排序。
CREATE SEQUENCE model_publication_seq;
ALTER TABLE config_version ADD COLUMN publication_seq BIGINT;
WITH ordered AS MATERIALIZED (
    SELECT c.project_id, c.config_id, c.version,
           row_number() OVER (ORDER BY max(a.occurred_at::timestamptz) NULLS FIRST,
               CASE WHEN c.version ~ '^[0-9]{1,50}$' THEN c.version::numeric END NULLS FIRST,
               c.version COLLATE "C", c.project_id, c.config_id) AS n
    FROM config_version c
    LEFT JOIN model_job j ON j.project_id=c.project_id AND 'model:' || j.model_id=c.config_id AND j.version=c.version
    LEFT JOIN audit_event a ON a.project_id=j.project_id AND a.business_ref=j.job_id AND a.action='modelJobRegistered'
    WHERE c.kind='model' AND c.state='published'
    GROUP BY c.project_id,c.config_id,c.version
)
UPDATE config_version c SET publication_seq=o.n FROM ordered o
WHERE (c.project_id,c.config_id,c.version)=(o.project_id,o.config_id,o.version);
SELECT setval('model_publication_seq', COALESCE(MAX(publication_seq), 0) + 1, false) FROM config_version;
CREATE FUNCTION assign_model_publication_seq() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.kind='model' AND NEW.state='published' AND NEW.publication_seq IS NULL THEN
        NEW.publication_seq := nextval('model_publication_seq');
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER model_publication_sequence BEFORE INSERT OR UPDATE OF state ON config_version
FOR EACH ROW EXECUTE FUNCTION assign_model_publication_seq();
CREATE INDEX published_model_versions ON config_version(project_id,config_id,publication_seq DESC)
WHERE kind='model' AND state='published';
ALTER TABLE business_run ADD COLUMN next_poll_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP;
ALTER TABLE business_run ADD COLUMN poll_failures INTEGER NOT NULL DEFAULT 0;
CREATE INDEX due_run_status ON business_run(next_poll_at, project_id, run_id) WHERE compute IN ('accepted','running');

