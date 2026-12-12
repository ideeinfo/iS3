-- 与归档的行锁互斥，覆盖批量导入以及脱离浏览器会话的后台写入。
CREATE FUNCTION guard_active_project() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    target text;
BEGIN
    IF TG_OP = 'DELETE' THEN target := OLD.project_id; ELSE target := NEW.project_id; END IF;
    IF TG_OP = 'UPDATE' AND OLD.project_id <> NEW.project_id THEN
        RAISE EXCEPTION USING ERRCODE='P3101', MESSAGE='不能跨工程改写记录';
    END IF;
    -- 归档不能阻止已经超时的上传会话回收临时文件。
    IF TG_TABLE_NAME='upload_session' AND TG_OP='UPDATE' THEN
        IF OLD.state='open' AND NEW.state='expired' AND OLD.expires_at<=now()
            AND (to_jsonb(OLD)-'state')=(to_jsonb(NEW)-'state') THEN RETURN NEW; END IF;
    END IF;
    PERFORM 1 FROM project WHERE project_id=target AND status='active' FOR SHARE;
    IF NOT FOUND THEN
        RAISE EXCEPTION USING ERRCODE='P3101', MESSAGE='工程已归档，请先恢复工程';
    END IF;
    IF TG_OP = 'DELETE' THEN RETURN OLD; END IF;
    RETURN NEW;
END;
$$;

DO $$
DECLARE
    entity text;
BEGIN
    FOREACH entity IN ARRAY ARRAY[
        'project_spatial','project_setup_draft','project_setup_head','project_setup_publication',
        'facility','object_relation','object_dictionary_attributes','meta_dict','business_data_row',
        'business_dataset','business_dataset_import','facility_zone_profile','facility_zone_result_mapping',
        'asset_version','asset_bundle_entry','asset_folder','upload_session','online_gis_job','model_job',
        'config_version','spatial_model_registration','measurement_point_location','twin_group',
        'channel_binding','iot_product','iot_task','iot_device','iot_device_channel','iot_channel_revision',
        'iot_standard_channel','iot_measurement_version','iot_wire_channel','iot_device_source_period',
        'iot_facility_zone_binding_set','twin_iot_unified_binding','observation','monitoring_alert_rule',
        'monitoring_alert','monitoring_channel_activity','analysis_operator','analysis_task_attempt',
        'publication_delivery','publication_delivery_attempt','terminal_receipt','iot_trial_receipt',
        'analysis_task','run_input','business_run','result_record','result_frame','spatial_run_result',
        'work_queue','event_record','scene_check','sync_batch','offline_sync_file','offline_package',
        'emergency_event','emergency_plot','emergency_plan','publication','plan_evidence','twin_blueprint',
        'assistant_knowledge_source','assistant_knowledge_chunk','service_version','algo_registration'
    ] LOOP
        EXECUTE format('CREATE TRIGGER project_active_before_write BEFORE INSERT OR UPDATE OR DELETE ON %I
            FOR EACH ROW EXECUTE FUNCTION guard_active_project()',entity);
    END LOOP;
END;
$$;

CREATE FUNCTION guard_pending_project_work() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.status = 'archived' AND OLD.status = 'active' AND (
        EXISTS (SELECT 1 FROM work_queue WHERE project_id=NEW.project_id AND state IN ('queued','leased'))
        OR EXISTS (SELECT 1 FROM upload_session WHERE project_id=NEW.project_id AND
            (state='committing' OR (state='open' AND expires_at>now())))
        OR EXISTS (SELECT 1 FROM publication_delivery WHERE project_id=NEW.project_id AND state IN ('queued','sending'))
        OR EXISTS (SELECT 1 FROM online_gis_job WHERE project_id=NEW.project_id AND state='running')
    ) THEN
        RAISE EXCEPTION USING ERRCODE='P3102', MESSAGE='有任务正在执行，请完成或取消后归档';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER project_pending_before_archive BEFORE UPDATE OF status ON project
    FOR EACH ROW EXECUTE FUNCTION guard_pending_project_work();

CREATE TRIGGER project_active_before_write BEFORE INSERT OR UPDATE OR DELETE ON flood_run_summary
    FOR EACH ROW EXECUTE FUNCTION guard_active_project();
