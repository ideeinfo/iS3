CREATE TABLE analysis_operator (
    project_id   TEXT NOT NULL REFERENCES project,
    operator_id  TEXT NOT NULL,
    version      TEXT NOT NULL,
    title        TEXT NOT NULL,
    title_en     TEXT NOT NULL,
    profile_id   TEXT NOT NULL,
    transport    TEXT NOT NULL CHECK (transport IN ('http', 'docker')),
    input_schema JSONB NOT NULL CHECK (jsonb_typeof(input_schema) = 'object'),
    created_by   TEXT NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (project_id, operator_id, version)
);

CREATE TABLE analysis_task (
    project_id       TEXT NOT NULL REFERENCES project,
    task_id          UUID NOT NULL,
    queue_job_id     TEXT NOT NULL,
    object_id        TEXT NOT NULL,
    operator_id      TEXT NOT NULL,
    operator_version TEXT NOT NULL,
    profile_id       TEXT,
    input_asset_id   TEXT NOT NULL,
    input_version    TEXT NOT NULL,
    input_sha256     TEXT NOT NULL CHECK (length(input_sha256) = 64),
    parameters       JSONB NOT NULL CHECK (jsonb_typeof(parameters) = 'object'),
    result_asset_id  TEXT,
    result_version   TEXT,
    finished_at     TIMESTAMPTZ,
    created_by       TEXT NOT NULL,
    request_id       UUID NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (project_id, task_id),
    UNIQUE (project_id, queue_job_id),
    UNIQUE (project_id, created_by, request_id),
    FOREIGN KEY (project_id, queue_job_id) REFERENCES work_queue,
    FOREIGN KEY (project_id, object_id) REFERENCES facility,
    FOREIGN KEY (project_id, input_asset_id, input_version) REFERENCES asset_version,
    FOREIGN KEY (project_id, result_asset_id, result_version) REFERENCES asset_version MATCH SIMPLE,
    CHECK ((result_asset_id IS NULL) = (result_version IS NULL)),
    CHECK (result_asset_id IS NULL OR finished_at IS NOT NULL)
);

CREATE TABLE analysis_task_attempt (
    project_id   TEXT NOT NULL,
    task_id      UUID NOT NULL,
    queue_job_id TEXT NOT NULL,
    attempt      INTEGER NOT NULL CHECK (attempt > 0),
    started_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at  TIMESTAMPTZ,
    outcome      TEXT CHECK (outcome IN ('succeeded', 'failed', 'interrupted')),
    error_code   TEXT,
    PRIMARY KEY (project_id, queue_job_id, attempt),
    FOREIGN KEY (project_id, task_id) REFERENCES analysis_task,
    FOREIGN KEY (project_id, queue_job_id) REFERENCES work_queue,
    CHECK ((finished_at IS NULL) = (outcome IS NULL))
);

CREATE INDEX analysis_task_latest ON analysis_task (project_id, created_at DESC);
CREATE INDEX analysis_task_input ON analysis_task (project_id, input_asset_id, input_version);
CREATE INDEX analysis_task_result ON analysis_task (project_id, result_asset_id, result_version) WHERE result_asset_id IS NOT NULL;
CREATE INDEX analysis_task_attempt_history ON analysis_task_attempt (project_id, task_id, started_at DESC);
CREATE INDEX analysis_queue_ready ON work_queue (state, available_at, lease_until)
    WHERE kind = 'analysis.compute' AND state IN ('queued', 'leased');
