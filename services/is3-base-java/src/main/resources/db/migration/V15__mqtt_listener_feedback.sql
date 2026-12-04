ALTER TABLE iot_task
    ADD COLUMN listener_generation BIGINT NOT NULL DEFAULT 1,
    ADD COLUMN listener_status TEXT CHECK (listener_status IN ('pending','online','failed')),
    ADD COLUMN listener_seen_at TIMESTAMPTZ;
