-- 保留原始观测，质量修订另记原因与操作者。
ALTER TABLE observation
    ADD COLUMN manually_excluded boolean NOT NULL DEFAULT false,
    ADD COLUMN correction_revision bigint NOT NULL DEFAULT 0,
    ADD COLUMN correction_reason text,
    ADD COLUMN corrected_at timestamptz,
    ADD COLUMN corrected_by text,
    ADD CONSTRAINT observation_correction_complete CHECK (
        (correction_revision = 0 AND NOT manually_excluded AND corrected_at IS NULL
         AND corrected_by IS NULL AND correction_reason IS NULL)
        OR (correction_revision > 0 AND corrected_at IS NOT NULL AND corrected_by IS NOT NULL
            AND length(correction_reason) > 0)
    );

CREATE TABLE monitoring_alert_rule (
    project_id text NOT NULL REFERENCES project,
    rule_id uuid NOT NULL DEFAULT gen_random_uuid(),
    revision bigint NOT NULL DEFAULT 1 CHECK (revision > 0),
    name text NOT NULL CHECK (length(name) BETWEEN 1 AND 120),
    point_id text,
    measurement_code text,
    measurement_ver text,
    kind text NOT NULL CHECK (kind IN ('threshold','rate','offline')),
    severity text NOT NULL CHECK (severity IN ('notice','warning','alarm','critical')),
    direction text CHECK (direction IN ('above','below')),
    limit_value double precision,
    unit text,
    window_seconds integer CHECK (window_seconds BETWEEN 1 AND 604800),
    enabled boolean NOT NULL,
    activated_at timestamptz NOT NULL,
    updated_by text NOT NULL,
    PRIMARY KEY (project_id,rule_id),
    FOREIGN KEY (project_id,point_id) REFERENCES facility,
    FOREIGN KEY (project_id,measurement_code,measurement_ver) REFERENCES iot_measurement_version,
    CHECK ((point_id IS NOT NULL AND measurement_code IS NULL AND measurement_ver IS NULL)
        OR (point_id IS NULL AND measurement_code IS NOT NULL AND measurement_ver IS NOT NULL)),
    CHECK ((kind = 'offline' AND direction IS NULL AND limit_value IS NULL AND unit IS NULL
            AND window_seconds IS NOT NULL)
        OR (kind IN ('threshold','rate') AND direction IS NOT NULL AND limit_value IS NOT NULL
            AND limit_value NOT IN ('Infinity','-Infinity','NaN') AND unit IS NOT NULL AND length(unit) > 0
            AND ((kind='threshold' AND window_seconds IS NULL) OR (kind='rate' AND window_seconds IS NOT NULL))))
);
CREATE INDEX monitoring_rule_point ON monitoring_alert_rule(project_id,point_id) WHERE enabled AND point_id IS NOT NULL;
CREATE INDEX monitoring_rule_measurement ON monitoring_alert_rule(project_id,measurement_code,measurement_ver)
    WHERE enabled AND measurement_code IS NOT NULL;

-- 实时心跳按实际接收时间登记。历史补录不会改变断线状态。
CREATE TABLE monitoring_channel_activity (
    project_id text NOT NULL,
    device_id text NOT NULL,
    channel text NOT NULL,
    point_id text NOT NULL,
    binding_from text NOT NULL,
    received_at timestamptz NOT NULL,
    PRIMARY KEY (project_id,device_id,channel,point_id),
    FOREIGN KEY (project_id,point_id) REFERENCES facility
);
CREATE TABLE monitoring_alert (
    project_id text NOT NULL,
    alert_id uuid NOT NULL DEFAULT gen_random_uuid(),
    rule_id uuid NOT NULL,
    rule_revision bigint NOT NULL,
    rule_name text NOT NULL,
    kind text NOT NULL CHECK (kind IN ('threshold','rate','offline')),
    severity text NOT NULL CHECK (severity IN ('notice','warning','alarm','critical')),
    point_id text NOT NULL,
    device_id text NOT NULL,
    channel text NOT NULL,
    opened_at timestamptz NOT NULL,
    resolved_at timestamptz,
    sampled_at timestamptz,
    sample_seq integer,
    value double precision,
    unit text,
    PRIMARY KEY (project_id,alert_id),
    FOREIGN KEY (project_id,rule_id) REFERENCES monitoring_alert_rule,
    FOREIGN KEY (project_id,point_id) REFERENCES facility,
    CHECK ((sampled_at IS NULL) = (sample_seq IS NULL)),
    CHECK (resolved_at IS NULL OR resolved_at >= opened_at)
);
CREATE UNIQUE INDEX monitoring_one_open_alert ON monitoring_alert(project_id,rule_id,device_id,channel,point_id)
    WHERE resolved_at IS NULL;
CREATE INDEX monitoring_alert_timeline ON monitoring_alert(project_id,opened_at DESC,alert_id);
CREATE INDEX monitoring_alert_active_point ON monitoring_alert(project_id,point_id,opened_at DESC)
    WHERE resolved_at IS NULL;
