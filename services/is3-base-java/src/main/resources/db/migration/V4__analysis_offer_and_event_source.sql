ALTER TABLE business_run ADD COLUMN offered_manifests_json TEXT;

ALTER TABLE event_record
    ADD COLUMN source TEXT NOT NULL DEFAULT 'manual'
        CHECK (source IN ('trainingNotice', 'observation', 'manual'));
