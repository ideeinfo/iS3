ALTER TABLE command_log
    ADD COLUMN target_path TEXT,
    ADD COLUMN response_status INTEGER CHECK (response_status BETWEEN 200 AND 299),
    ADD COLUMN response_json TEXT,
    ADD CHECK ((response_status IS NULL) = (response_json IS NULL));

ALTER TABLE work_queue
    ALTER COLUMN lease_until TYPE TIMESTAMPTZ USING lease_until::TIMESTAMPTZ,
    ADD COLUMN available_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP;

CREATE INDEX work_by_project_kind ON work_queue (project_id, kind, state, available_at, lease_until, job_id);

ALTER TABLE audit_event
    ALTER COLUMN occurred_at TYPE TIMESTAMPTZ USING occurred_at::TIMESTAMPTZ;
