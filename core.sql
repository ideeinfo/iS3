-- iS3 V0.2 概念验证（含官方案例数字基础设施建造链路与 Builtin/SUITGP 双引擎配置）。UTF-8。
-- 可在 SQLite 3 / PostgreSQL 中直接执行。
-- 时间字段约定：SQLite 试验库由服务端统一规范化为固定精度 UTC ISO-8601 字符串（以 Z 结尾）以保证字典序排序一致；
-- PostgreSQL 生产部署请将全部时间列映射为 TIMESTAMPTZ，并对 object_relation / channel_binding 启用 tstzrange + EXCLUDE USING gist 防止历史闭区间重叠。
CREATE TABLE project (
    project_id TEXT PRIMARY KEY, name TEXT NOT NULL,
    case_id TEXT NOT NULL CHECK (length(trim(case_id)) > 0 AND length(case_id) <= 80)
);
CREATE TABLE project_spatial (
 project_id TEXT PRIMARY KEY REFERENCES project, origin_lon DOUBLE PRECISION NOT NULL, origin_lat DOUBLE PRECISION NOT NULL,
 local_crs TEXT NOT NULL, default_view_json TEXT NOT NULL);
-- 会话表只存摘要。测试账号凭证由本地环境初始化。
CREATE TABLE user_account (
 account_id TEXT PRIMARY KEY,
 username TEXT NOT NULL UNIQUE,
 login_alias TEXT UNIQUE CHECK(login_alias=lower(login_alias) AND length(login_alias) BETWEEN 1 AND 32),
 display_name TEXT NOT NULL,
 org_unit TEXT NOT NULL,
 password_hash TEXT,
 sso_subject TEXT UNIQUE,
 principal_type TEXT NOT NULL DEFAULT 'human' CHECK (principal_type IN ('human','service','agent')),
 default_role TEXT NOT NULL CHECK(default_role IN ('project_admin','iot_engineer','operator','authorizer','viewer','adapter','worker','config_assistant')),
 allowed_roles_json TEXT NOT NULL,
 status TEXT NOT NULL CHECK(status IN ('active','disabled')),
 is_test_account BOOLEAN NOT NULL DEFAULT FALSE,
 CHECK (
    (principal_type='human' AND default_role IN ('project_admin','iot_engineer','operator','authorizer','viewer'))
    OR (principal_type='service' AND default_role IN ('adapter','worker') AND password_hash IS NULL AND sso_subject IS NULL)
    OR (principal_type='agent' AND default_role='config_assistant' AND password_hash IS NULL AND sso_subject IS NULL)
 )
);

CREATE TABLE user_account_project (
 account_id TEXT NOT NULL REFERENCES user_account ON DELETE CASCADE,
 project_id TEXT NOT NULL REFERENCES project ON DELETE CASCADE,
 PRIMARY KEY(account_id, project_id)
);

CREATE TABLE auth_session (
 token_hash TEXT PRIMARY KEY,
 account_id TEXT NOT NULL,
 project_id TEXT NOT NULL,
 role_name TEXT NOT NULL CHECK(role_name IN ('project_admin','iot_engineer','operator','authorizer','viewer')),
 expires_at TEXT NOT NULL,
 FOREIGN KEY(account_id, project_id) REFERENCES user_account_project ON DELETE CASCADE
);

CREATE INDEX auth_session_expires ON auth_session (expires_at);
CREATE INDEX auth_session_account_project ON auth_session (account_id, project_id);

CREATE TABLE auth_mock_sso_use (
 proof_nonce TEXT PRIMARY KEY,
 expires_at TEXT NOT NULL
);

CREATE TABLE principal_role (
 project_id TEXT NOT NULL REFERENCES project, principal TEXT NOT NULL, role_name TEXT NOT NULL, granted_at TEXT NOT NULL,
 PRIMARY KEY(project_id,principal,role_name),
 CHECK(role_name IN ('project_admin','iot_engineer','operator','authorizer','viewer','adapter','worker','config_assistant')));
CREATE TABLE twin_blueprint (
 project_id TEXT NOT NULL REFERENCES project, blueprint_id TEXT NOT NULL, version TEXT NOT NULL,
 created_by TEXT NOT NULL, created_role TEXT NOT NULL, blueprint_json TEXT NOT NULL, dry_run_json TEXT,
 approved_by TEXT, state TEXT NOT NULL CHECK(state IN ('draft','dryRunPassed','committed','rejected')),
 PRIMARY KEY(project_id,blueprint_id,version),
 CHECK(state<>'committed' OR approved_by IS NOT NULL),
 CHECK(created_role<>'config_assistant' OR state<>'committed' OR approved_by<>created_by));
CREATE TABLE algo_registration (
 project_id TEXT NOT NULL REFERENCES project, service_id TEXT NOT NULL, version TEXT NOT NULL,
 provider TEXT NOT NULL CHECK(provider IN ('mock_builtin','python_plugin','tongyan_adapter')),
 input_mode TEXT NOT NULL CHECK(input_mode IN ('file_manifest','tabular_json')),
 output_kind TEXT NOT NULL CHECK(output_kind IN ('raster','node','curve','twin_metric')),
 case_style TEXT NOT NULL DEFAULT 'snake_case' CHECK(case_style IN ('snake_case','camelCase')),
 mapping_json TEXT NOT NULL, endpoint_url TEXT NOT NULL,
 PRIMARY KEY(project_id,service_id,version));
CREATE TABLE meta_dict (
 project_id TEXT NOT NULL REFERENCES project, dict_code TEXT NOT NULL, version TEXT NOT NULL,
 kind TEXT NOT NULL CHECK(kind IN ('general','timeseries')), label TEXT NOT NULL,
 schema_json TEXT NOT NULL, state TEXT NOT NULL CHECK(state IN ('draft','published')),
 PRIMARY KEY(project_id,dict_code,version));
CREATE TABLE facility (
 project_id TEXT NOT NULL REFERENCES project, object_id TEXT NOT NULL, kind TEXT NOT NULL, label TEXT NOT NULL,
 PRIMARY KEY(project_id,object_id));
CREATE TABLE object_relation (
 project_id TEXT NOT NULL, child_id TEXT NOT NULL, parent_id TEXT NOT NULL, valid_from TEXT NOT NULL, valid_to TEXT,
 PRIMARY KEY(project_id,child_id,valid_from),
 FOREIGN KEY(project_id,child_id) REFERENCES facility, FOREIGN KEY(project_id,parent_id) REFERENCES facility,
 CHECK(child_id <> parent_id), CHECK(valid_to IS NULL OR valid_to > valid_from));
CREATE UNIQUE INDEX one_current_parent ON object_relation(project_id,child_id) WHERE valid_to IS NULL;
CREATE TABLE model_job (
 project_id TEXT NOT NULL REFERENCES project, job_id TEXT NOT NULL, model_id TEXT NOT NULL, version TEXT NOT NULL,
 layer_role TEXT NOT NULL CHECK(layer_role IN ('basemap','interactive')), source_format TEXT NOT NULL,
 engine_mode TEXT NOT NULL CHECK(engine_mode IN ('builtin','suitgp')), suitgp_project_id TEXT,
 transform_json TEXT NOT NULL, state TEXT NOT NULL CHECK(state IN ('queued','running','published','failed')),
 PRIMARY KEY(project_id,job_id),
 CHECK(engine_mode<>'suitgp' OR suitgp_project_id IS NOT NULL));
CREATE TABLE config_version (
 project_id TEXT NOT NULL REFERENCES project, config_id TEXT NOT NULL, version TEXT NOT NULL, kind TEXT NOT NULL,
 state TEXT NOT NULL CHECK(state IN ('draft','published','retired')), config_json TEXT NOT NULL,
 PRIMARY KEY(project_id,config_id,version));
CREATE TABLE import_preview (
 project_id TEXT NOT NULL REFERENCES project, preview_id TEXT NOT NULL, input_hash TEXT NOT NULL, proposed_json TEXT NOT NULL,
 state TEXT NOT NULL CHECK(state IN ('previewed','committed','stale')), decision_json TEXT, PRIMARY KEY(project_id,preview_id));
CREATE TABLE iot_product (
 project_id TEXT NOT NULL REFERENCES project, product_id TEXT NOT NULL, version TEXT NOT NULL,
 dict_code TEXT NOT NULL, dict_ver TEXT NOT NULL, spec_json TEXT NOT NULL,
 PRIMARY KEY(project_id,product_id,version),
 FOREIGN KEY(project_id,dict_code,dict_ver) REFERENCES meta_dict);
CREATE TABLE iot_task (
 project_id TEXT NOT NULL REFERENCES project, task_code TEXT NOT NULL, product_id TEXT NOT NULL, product_ver TEXT NOT NULL,
 protocol TEXT NOT NULL CHECK(protocol IN ('mqtt','http','replay')), endpoint_json TEXT NOT NULL,
 state TEXT NOT NULL CHECK(state IN ('draft','online','stopped')),
 listener_generation BIGINT NOT NULL DEFAULT 1,
 listener_status TEXT CHECK(listener_status IN ('pending','online','failed')), listener_seen_at TIMESTAMPTZ,
 PRIMARY KEY(project_id,task_code),
 FOREIGN KEY(project_id,product_id,product_ver) REFERENCES iot_product);
CREATE TABLE iot_preview (
 project_id TEXT NOT NULL REFERENCES project, preview_id TEXT NOT NULL, input_hash TEXT NOT NULL, template_json TEXT NOT NULL,
 samples_json TEXT NOT NULL, state TEXT NOT NULL CHECK(state IN ('previewed','activated','stale')), created_at TEXT NOT NULL,
 PRIMARY KEY(project_id,preview_id));
CREATE TABLE channel_binding (
 project_id TEXT NOT NULL, device_id TEXT NOT NULL, channel TEXT NOT NULL, valid_from TEXT NOT NULL, valid_to TEXT,
 point_id TEXT NOT NULL, template_id TEXT NOT NULL, template_ver TEXT NOT NULL,
 PRIMARY KEY(project_id,device_id,channel,valid_from), FOREIGN KEY(project_id,point_id) REFERENCES facility,
 FOREIGN KEY(project_id,template_id,template_ver) REFERENCES config_version,
 CHECK(valid_to IS NULL OR valid_to > valid_from));
CREATE UNIQUE INDEX one_current_binding ON channel_binding(project_id,device_id,channel) WHERE valid_to IS NULL;
CREATE TABLE twin_group (
 project_id TEXT NOT NULL REFERENCES project, group_id TEXT NOT NULL, template_code TEXT NOT NULL, label TEXT NOT NULL,
 model_id TEXT NOT NULL, main_dict_code TEXT NOT NULL, main_dict_ver TEXT NOT NULL,
 filter_json TEXT NOT NULL, sub_bindings_json TEXT NOT NULL,
 state TEXT NOT NULL CHECK(state IN ('draft','published')),
 PRIMARY KEY(project_id,group_id),
 FOREIGN KEY(project_id,main_dict_code,main_dict_ver) REFERENCES meta_dict);
CREATE TABLE observation (
 project_id TEXT NOT NULL, device_id TEXT NOT NULL, channel TEXT NOT NULL, sampled_at TEXT NOT NULL, seq INTEGER NOT NULL,
 point_id TEXT NOT NULL, received_at TEXT NOT NULL, raw_hash TEXT NOT NULL, raw_json TEXT NOT NULL, raw_value DOUBLE PRECISION,
 raw_unit TEXT NOT NULL, value_si DOUBLE PRECISION, unit_si TEXT NOT NULL, quality TEXT NOT NULL,
 template_id TEXT NOT NULL, template_ver TEXT NOT NULL,
 PRIMARY KEY(project_id,device_id,channel,sampled_at,seq), FOREIGN KEY(project_id,point_id) REFERENCES facility,
 FOREIGN KEY(project_id,template_id,template_ver) REFERENCES config_version,
 CHECK(quality IN ('good','late','missing')),CHECK((quality='missing' AND value_si IS NULL) OR (quality<>'missing' AND value_si IS NOT NULL)));
CREATE INDEX obs_point_time ON observation(project_id,point_id,sampled_at);
CREATE TABLE asset_version (
 project_id TEXT NOT NULL REFERENCES project, asset_id TEXT NOT NULL, version TEXT NOT NULL, media_type TEXT NOT NULL,
 byte_size BIGINT NOT NULL CHECK(byte_size>=0), sha256 TEXT NOT NULL CHECK(length(sha256)=64), storage_key TEXT NOT NULL,
 scope TEXT NOT NULL CHECK(scope IN ('sandbox','project','shared','private')), source_filename TEXT,
 PRIMARY KEY(project_id,asset_id,version));
CREATE TABLE service_version (
 project_id TEXT NOT NULL REFERENCES project, service_id TEXT NOT NULL, version TEXT NOT NULL, mode TEXT NOT NULL,
 descriptor_json TEXT NOT NULL, PRIMARY KEY(project_id,service_id,version), CHECK(mode IN ('fixture','private','plugin')));
CREATE TABLE event_record (
 project_id TEXT NOT NULL,event_id TEXT NOT NULL,object_id TEXT NOT NULL,source_time TEXT NOT NULL,summary TEXT NOT NULL,
 source TEXT NOT NULL DEFAULT 'manual' CHECK(source IN ('sandboxNotice','observation','manual')),
 PRIMARY KEY(project_id,event_id),FOREIGN KEY(project_id,object_id) REFERENCES facility);
CREATE TABLE sync_batch (
 project_id TEXT NOT NULL REFERENCES project,origin_node TEXT NOT NULL,batch_id TEXT NOT NULL,local_run_id TEXT NOT NULL,digest TEXT NOT NULL,
 status TEXT NOT NULL CHECK(status IN ('waitingFiles','accepted')),manifest_json TEXT NOT NULL,
 PRIMARY KEY(project_id,origin_node,batch_id), UNIQUE(project_id,batch_id));
CREATE TABLE business_run (
 project_id TEXT NOT NULL,run_id TEXT NOT NULL,event_id TEXT NOT NULL,object_id TEXT NOT NULL,service_id TEXT NOT NULL,service_ver TEXT NOT NULL,
 snapshot_id TEXT NOT NULL,snapshot_json TEXT NOT NULL,parent_run_id TEXT,relation TEXT,trigger_time TEXT,scenario_start TEXT NOT NULL,
 origin_node TEXT NOT NULL DEFAULT 'fixed',sync_batch_id TEXT,superseded_by TEXT,
 task_id TEXT,compute TEXT NOT NULL,ingest TEXT NOT NULL,display_state TEXT NOT NULL,revision INTEGER NOT NULL DEFAULT 0,
 PRIMARY KEY(project_id,run_id),FOREIGN KEY(project_id,event_id) REFERENCES event_record, FOREIGN KEY(project_id,object_id) REFERENCES facility,
 FOREIGN KEY(project_id,service_id,service_ver) REFERENCES service_version, FOREIGN KEY(project_id,parent_run_id) REFERENCES business_run,
 FOREIGN KEY(project_id,superseded_by) REFERENCES business_run, FOREIGN KEY(project_id,sync_batch_id) REFERENCES sync_batch(project_id,batch_id),
 UNIQUE(project_id,service_id,service_ver,task_id),
 CHECK(compute IN ('needsInput','submitting','uncertain','accepted','running','succeeded','failed','cancelled')),
 CHECK(ingest IN ('pending','receiving','ready','failed')),CHECK(display_state IN ('pending','ready','unmapped')),
 CHECK((parent_run_id IS NULL AND relation IS NULL) OR (parent_run_id IS NOT NULL AND relation IN ('secondary','recompute'))),
 CHECK(relation IS NULL OR relation<>'secondary' OR trigger_time IS NOT NULL));
CREATE UNIQUE INDEX one_secondary_per_trigger ON business_run(project_id,parent_run_id,service_id,service_ver,snapshot_id,trigger_time) WHERE relation='secondary' AND compute<>'cancelled';
CREATE TABLE run_input (
 project_id TEXT NOT NULL,run_id TEXT NOT NULL,asset_id TEXT NOT NULL,asset_ver TEXT NOT NULL,
 PRIMARY KEY(project_id,run_id,asset_id,asset_ver),FOREIGN KEY(project_id,run_id) REFERENCES business_run,
 FOREIGN KEY(project_id,asset_id,asset_ver) REFERENCES asset_version);
CREATE TABLE result_record (
 project_id TEXT NOT NULL,result_id TEXT NOT NULL,run_id TEXT NOT NULL,object_id TEXT NOT NULL,model_ver TEXT NOT NULL,grid_ver TEXT NOT NULL,
 quantity TEXT NOT NULL,native_unit TEXT NOT NULL,manifest_json TEXT NOT NULL,PRIMARY KEY(project_id,result_id),
 FOREIGN KEY(project_id,run_id) REFERENCES business_run, FOREIGN KEY(project_id,object_id) REFERENCES facility);
CREATE TABLE result_frame (
 project_id TEXT NOT NULL,result_id TEXT NOT NULL,simulation_time TEXT NOT NULL,asset_id TEXT NOT NULL,asset_ver TEXT NOT NULL,
 PRIMARY KEY(project_id,result_id,simulation_time,asset_id,asset_ver),FOREIGN KEY(project_id,result_id) REFERENCES result_record,
 FOREIGN KEY(project_id,asset_id,asset_ver) REFERENCES asset_version);
CREATE TABLE plan_evidence (
 project_id TEXT NOT NULL,event_id TEXT NOT NULL,plan_id TEXT NOT NULL,version TEXT NOT NULL,clause TEXT NOT NULL,evidence_json TEXT NOT NULL,
 PRIMARY KEY(project_id,event_id,plan_id,version,clause),FOREIGN KEY(project_id,event_id) REFERENCES event_record);
CREATE TABLE publication (
 project_id TEXT NOT NULL,publication_id TEXT NOT NULL,version TEXT NOT NULL,event_id TEXT NOT NULL,draft_by TEXT NOT NULL,
 target TEXT NOT NULL,channel TEXT NOT NULL,expires_at TEXT NOT NULL,approved_by TEXT,approved_at TEXT,approved_hash TEXT,
 revoked_by TEXT,revoked_at TEXT,body_json TEXT NOT NULL,
 mode TEXT NOT NULL CHECK(mode IN ('sandbox','operational')),approval TEXT NOT NULL CHECK(approval IN ('draft','approved','revoked','expired')),
 PRIMARY KEY(project_id,publication_id,version),FOREIGN KEY(project_id,event_id) REFERENCES event_record,
 CHECK(approval<>'approved' OR (approved_by IS NOT NULL AND approved_by<>draft_by AND approved_hash IS NOT NULL AND approved_at IS NOT NULL)),
 CHECK(approval<>'revoked' OR (revoked_by IS NOT NULL AND revoked_at IS NOT NULL)));
CREATE TABLE terminal_receipt (
 project_id TEXT NOT NULL,publication_id TEXT NOT NULL,pub_ver TEXT NOT NULL,receipt_id TEXT NOT NULL,target TEXT NOT NULL,
 stage TEXT NOT NULL CHECK(stage IN ('accepted','delivered','displayed','broadcast','failed')),occurred_at TEXT NOT NULL,evidence_id TEXT,evidence_ver TEXT,
 PRIMARY KEY(project_id,publication_id,pub_ver,target,receipt_id),FOREIGN KEY(project_id,publication_id,pub_ver) REFERENCES publication,
 FOREIGN KEY(project_id,evidence_id,evidence_ver) REFERENCES asset_version,
 CHECK((evidence_id IS NULL)=(evidence_ver IS NULL)),CHECK(stage NOT IN ('displayed','broadcast') OR (evidence_id IS NOT NULL AND evidence_ver IS NOT NULL)));
CREATE TABLE command_log (
 project_id TEXT NOT NULL REFERENCES project,principal TEXT NOT NULL,operation TEXT NOT NULL,idem_key TEXT NOT NULL,body_sha TEXT NOT NULL,
 resource_ref TEXT,state TEXT NOT NULL,PRIMARY KEY(project_id,principal,operation,idem_key));
CREATE TABLE work_queue (
 project_id TEXT NOT NULL REFERENCES project,job_id TEXT NOT NULL,kind TEXT NOT NULL,business_ref TEXT NOT NULL,payload_json TEXT NOT NULL,
 state TEXT NOT NULL CHECK(state IN ('queued','leased','done','held')),attempts INTEGER NOT NULL DEFAULT 0,lease_until TEXT,
 PRIMARY KEY(project_id,job_id));
CREATE INDEX available_work ON work_queue(state,lease_until);
CREATE TABLE audit_event (
 project_id TEXT NOT NULL REFERENCES project,entry_id TEXT NOT NULL,business_ref TEXT NOT NULL,actor TEXT NOT NULL,action TEXT NOT NULL,
 occurred_at TEXT NOT NULL,detail_json TEXT NOT NULL,PRIMARY KEY(project_id,entry_id));
CREATE TABLE scene_check (
 project_id TEXT NOT NULL,run_id TEXT NOT NULL,scene_id TEXT NOT NULL,scene_ver TEXT NOT NULL,result_id TEXT NOT NULL,
 site TEXT NOT NULL CHECK(site IN ('fixed','vehicle')),engine_mode TEXT NOT NULL DEFAULT 'builtin' CHECK(engine_mode IN ('builtin','suitgp')),
 grid_ver TEXT NOT NULL,checked_at TEXT NOT NULL,
 outcome TEXT NOT NULL CHECK(outcome IN ('verified','unmapped','mismatch')),sample_json TEXT NOT NULL,
 PRIMARY KEY(project_id,run_id,scene_id,scene_ver,result_id,site,engine_mode,checked_at),
 FOREIGN KEY(project_id,run_id) REFERENCES business_run,FOREIGN KEY(project_id,scene_id,scene_ver) REFERENCES config_version,
 FOREIGN KEY(project_id,result_id) REFERENCES result_record);

CREATE TABLE twin_iot_unified_binding (
 project_id TEXT NOT NULL,binding_id TEXT NOT NULL,
 site_mode TEXT NOT NULL DEFAULT 'fixed' CHECK(site_mode IN ('fixed','vehicle')),
 gateway_id TEXT NOT NULL,device_id TEXT NOT NULL,channel_code TEXT NOT NULL,
 point_id TEXT NOT NULL,product_id TEXT NOT NULL,product_ver TEXT NOT NULL,
 engine_mode TEXT NOT NULL DEFAULT 'suitgp' CHECK(engine_mode IN ('builtin','suitgp')),
 suitgp_project_id TEXT,bim_element_id TEXT NOT NULL,
 marker_coord_json TEXT NOT NULL,condition_rule_json TEXT NOT NULL,
 py_task_payload_json TEXT NOT NULL,
 status TEXT NOT NULL CHECK(status IN ('draft','active','paused')),
 PRIMARY KEY(project_id,binding_id),
 UNIQUE(project_id,device_id,channel_code),
 FOREIGN KEY(project_id,point_id) REFERENCES facility,
 FOREIGN KEY(project_id,product_id,product_ver) REFERENCES iot_product,
 CHECK(engine_mode<>'suitgp' OR suitgp_project_id IS NOT NULL));
