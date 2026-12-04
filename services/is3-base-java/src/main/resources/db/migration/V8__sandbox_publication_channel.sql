ALTER TABLE publication DROP CONSTRAINT publication_mode_check;
UPDATE publication SET mode = 'sandbox' WHERE mode = 'training';
ALTER TABLE publication ADD CONSTRAINT publication_mode_check CHECK (mode IN ('sandbox', 'operational'));

UPDATE asset_version SET scope = 'sandbox' WHERE scope = 'training';
ALTER TABLE asset_version ADD CONSTRAINT asset_version_scope_check CHECK (scope IN ('sandbox', 'project', 'shared', 'private')) NOT VALID;

ALTER TABLE event_record DROP CONSTRAINT event_record_source_check;
UPDATE event_record SET source = 'sandboxNotice' WHERE source = 'trainingNotice';
ALTER TABLE event_record ADD CONSTRAINT event_record_source_check CHECK (source IN ('sandboxNotice', 'observation', 'manual'));
