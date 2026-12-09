CREATE TABLE spatial_run_result (
    project_id text NOT NULL,
    run_id text NOT NULL,
    object_id text NOT NULL,
    computed_at timestamptz NOT NULL,
    payload jsonb NOT NULL,
    PRIMARY KEY (project_id, run_id, object_id),
    FOREIGN KEY (project_id, run_id) REFERENCES business_run(project_id, run_id)
);
CREATE INDEX spatial_run_result_by_object
    ON spatial_run_result (project_id, object_id, computed_at DESC, run_id DESC);
