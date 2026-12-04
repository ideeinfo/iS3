ALTER TABLE twin_iot_unified_binding ADD COLUMN revision BIGINT NOT NULL DEFAULT 1 CHECK (revision > 0);
-- Keep revision monotonic even while the previous application image drains requests.
CREATE FUNCTION increment_binding_revision() RETURNS trigger LANGUAGE plpgsql AS '
BEGIN
    NEW.revision := OLD.revision + 1;
    RETURN NEW;
END;
';
CREATE TRIGGER binding_revision_before_update BEFORE UPDATE ON twin_iot_unified_binding
    FOR EACH ROW EXECUTE FUNCTION increment_binding_revision();
CREATE INDEX audit_binding_revisions ON audit_event(project_id,business_ref,entry_id) WHERE action='unifyIotTwinBinding';
CREATE INDEX facility_point_directory ON facility(project_id,object_id) WHERE kind IN ('point','monitor_point');
CREATE INDEX binding_by_point ON twin_iot_unified_binding(project_id,point_id,site_mode,binding_id) WHERE status='active';
