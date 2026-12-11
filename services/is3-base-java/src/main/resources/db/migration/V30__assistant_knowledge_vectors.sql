CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE assistant_knowledge_source (
    project_id   TEXT NOT NULL REFERENCES project,
    kind         TEXT NOT NULL CHECK (kind IN ('plan', 'pdf')),
    source_id    TEXT NOT NULL,
    version      TEXT NOT NULL,
    object_id    TEXT,
    title        TEXT NOT NULL,
    digest       TEXT NOT NULL CHECK (length(digest) = 64),
    model_key    TEXT NOT NULL,
    valid_from   TIMESTAMPTZ,
    valid_until  TIMESTAMPTZ,
    indexed_by   TEXT NOT NULL,
    indexed_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (project_id, kind, source_id, version),
    FOREIGN KEY (project_id, object_id) REFERENCES facility,
    CHECK (kind <> 'plan' OR (valid_from IS NOT NULL AND valid_until IS NOT NULL))
);

CREATE TABLE assistant_knowledge_chunk (
    project_id TEXT NOT NULL,
    kind       TEXT NOT NULL,
    source_id  TEXT NOT NULL,
    version    TEXT NOT NULL,
    chunk      INTEGER NOT NULL,
    section    TEXT NOT NULL,
    page       INTEGER CHECK (page > 0),
    content    TEXT NOT NULL CHECK (length(content) BETWEEN 1 AND 2000),
    embedding  vector(1024) NOT NULL,
    PRIMARY KEY (project_id, kind, source_id, version, chunk),
    FOREIGN KEY (project_id, kind, source_id, version)
        REFERENCES assistant_knowledge_source ON DELETE CASCADE
);

CREATE INDEX assistant_knowledge_scope ON assistant_knowledge_source (project_id, model_key, object_id);

CREATE FUNCTION invalidate_assistant_plan_index() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM assistant_knowledge_source WHERE kind='plan' AND
        (project_id,source_id,version)=(OLD.project_id,OLD.plan_id,OLD.version);
    RETURN OLD;
END;
$$;

CREATE TRIGGER assistant_plan_index_updated AFTER UPDATE ON emergency_plan
    FOR EACH ROW WHEN (OLD IS DISTINCT FROM NEW) EXECUTE FUNCTION invalidate_assistant_plan_index();
CREATE TRIGGER assistant_plan_index_removed AFTER DELETE ON emergency_plan
    FOR EACH ROW EXECUTE FUNCTION invalidate_assistant_plan_index();
