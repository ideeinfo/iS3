-- 新研判事件可引用物联告警或已接收的分析运行。旧事件仍由原接口读取。
CREATE TABLE emergency_event (
    project_id text NOT NULL,
    event_id text NOT NULL,
    mode text NOT NULL CHECK (mode IN ('operational','sandbox')),
    alert_id uuid,
    run_id text,
    created_at timestamptz NOT NULL,
    created_by text NOT NULL,
    PRIMARY KEY (project_id,event_id),
    UNIQUE NULLS NOT DISTINCT (project_id,mode,alert_id,run_id),
    FOREIGN KEY (project_id,event_id) REFERENCES event_record,
    FOREIGN KEY (project_id,alert_id) REFERENCES monitoring_alert,
    FOREIGN KEY (project_id,run_id) REFERENCES business_run,
    CHECK ((alert_id IS NOT NULL) <> (run_id IS NOT NULL))
);

CREATE TABLE emergency_plot (
    project_id text NOT NULL,
    event_id text NOT NULL,
    plot_id uuid NOT NULL DEFAULT gen_random_uuid(),
    kind text NOT NULL CHECK (kind IN ('risk','route')),
    label text NOT NULL CHECK (length(label) BETWEEN 1 AND 120),
    geometry public.geometry(Geometry,4326) NOT NULL,
    created_at timestamptz NOT NULL,
    created_by text NOT NULL,
    PRIMARY KEY (project_id,event_id,plot_id),
    FOREIGN KEY (project_id,event_id) REFERENCES emergency_event,
    CHECK (NOT public.ST_IsEmpty(geometry) AND public.ST_IsValid(geometry)),
    CHECK ((kind='risk' AND public.ST_GeometryType(geometry)='ST_Polygon')
        OR (kind='route' AND public.ST_GeometryType(geometry)='ST_LineString'))
);
CREATE INDEX emergency_plot_geometry ON emergency_plot USING gist(geometry);

-- 正式渠道的接受与接收确认分开记录。发送状态在进程重启后可核对。
ALTER TABLE publication ADD COLUMN channel_fingerprint text,
    ADD CONSTRAINT publication_channel_fingerprint CHECK (
        (mode='sandbox' AND channel_fingerprint IS NULL)
        OR (mode='operational' AND channel_fingerprint ~ '^[a-f0-9]{64}$' AND channel_fingerprint IS NOT NULL)
    ) NOT VALID;

CREATE TABLE publication_delivery (
    project_id text NOT NULL,
    publication_id text NOT NULL,
    pub_ver text NOT NULL,
    delivery_id uuid NOT NULL DEFAULT gen_random_uuid(),
    channel_fingerprint text NOT NULL CHECK (length(channel_fingerprint)=64),
    state text NOT NULL CHECK (state IN ('queued','sending','accepted','confirmed','failed','indeterminate','cancelled')),
    attempt integer NOT NULL DEFAULT 0 CHECK (attempt>=0),
    requested_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    lease_until timestamptz,
    result_code text,
    confirmed_by text,
    confirmation_reference text,
    PRIMARY KEY (project_id,publication_id,pub_ver),
    FOREIGN KEY (project_id,publication_id,pub_ver) REFERENCES publication,
    CHECK ((state='sending')=(lease_until IS NOT NULL)),
    CHECK ((state='confirmed')=(confirmed_by IS NOT NULL AND confirmation_reference IS NOT NULL))
);
CREATE INDEX publication_delivery_queue ON publication_delivery(requested_at,delivery_id)
    WHERE state='queued';

CREATE TABLE publication_delivery_attempt (
    project_id text NOT NULL,
    publication_id text NOT NULL,
    pub_ver text NOT NULL,
    attempt integer NOT NULL CHECK (attempt>0),
    started_at timestamptz NOT NULL,
    finished_at timestamptz,
    outcome text CHECK (outcome IN ('accepted','failed','indeterminate')),
    result_code text,
    PRIMARY KEY (project_id,publication_id,pub_ver,attempt),
    FOREIGN KEY (project_id,publication_id,pub_ver) REFERENCES publication_delivery,
    CHECK ((finished_at IS NULL)=(outcome IS NULL))
);
