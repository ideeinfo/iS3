-- 新建通道先按配置独立接入。存量绑定与观测只有签认后才补齐来源。
ALTER TABLE iot_product ALTER COLUMN dict_code DROP NOT NULL, ALTER COLUMN dict_ver DROP NOT NULL;
ALTER TABLE iot_product ADD CHECK ((dict_code IS NULL) = (dict_ver IS NULL));

CREATE TABLE iot_measurement_version (
    project_id text NOT NULL, measurement_code text NOT NULL, version text NOT NULL,
    label text NOT NULL, unit text NOT NULL, dict_code text NOT NULL, dict_ver text NOT NULL, field_code text NOT NULL,
    template_id text NOT NULL, template_ver text NOT NULL,
    PRIMARY KEY(project_id,measurement_code,version),
    FOREIGN KEY(project_id,dict_code,dict_ver) REFERENCES meta_dict,
    FOREIGN KEY(project_id,template_id,template_ver) REFERENCES config_version,
    CHECK (field_code <> '' AND unit <> '')
);
CREATE TABLE iot_standard_channel (
    project_id text NOT NULL, product_id text NOT NULL, product_ver text NOT NULL, standard_code text NOT NULL,
    measurement_code text NOT NULL, measurement_ver text NOT NULL, template_id text, template_ver text, payload_field_override text,
    PRIMARY KEY(project_id,product_id,product_ver,standard_code),
    FOREIGN KEY(project_id,product_id,product_ver) REFERENCES iot_product,
    FOREIGN KEY(project_id,measurement_code,measurement_ver) REFERENCES iot_measurement_version,
    FOREIGN KEY(project_id,template_id,template_ver) REFERENCES config_version,
    CHECK ((template_id IS NULL) = (template_ver IS NULL)), CHECK (payload_field_override IS NULL OR payload_field_override <> '')
);
CREATE TABLE iot_device (
    project_id text NOT NULL, device_id text NOT NULL, product_id text NOT NULL, product_ver text NOT NULL,
    site_id text, gateway_id text, protocol_address text, state text NOT NULL DEFAULT 'active',
    revision bigint NOT NULL DEFAULT 1 CHECK(revision > 0), registered_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(project_id,device_id), FOREIGN KEY(project_id,product_id,product_ver) REFERENCES iot_product,
    CHECK ((site_id IS NULL) = (gateway_id IS NULL)), CHECK (state IN ('active','retired','void'))
);
CREATE UNIQUE INDEX iot_device_source_address ON iot_device(project_id,site_id,gateway_id,protocol_address)
    WHERE state='active' AND protocol_address IS NOT NULL;
CREATE TABLE iot_device_source_period (
    project_id text NOT NULL, device_id text NOT NULL, site_id text NOT NULL, gateway_id text NOT NULL,
    protocol_address text, valid_from timestamptz NOT NULL, valid_to timestamptz, evidence_ref text NOT NULL,
    PRIMARY KEY(project_id,device_id,valid_from), FOREIGN KEY(project_id,device_id) REFERENCES iot_device,
    CHECK(valid_to IS NULL OR valid_to>valid_from)
);
CREATE UNIQUE INDEX iot_current_source ON iot_device_source_period(project_id,device_id) WHERE valid_to IS NULL;
CREATE TABLE iot_device_channel (
    project_id text NOT NULL, channel_id uuid NOT NULL DEFAULT gen_random_uuid(), device_id text NOT NULL,
    standard_code text NOT NULL, wire_code text, retired_at timestamptz, revision bigint NOT NULL DEFAULT 1 CHECK(revision>0),
    PRIMARY KEY(project_id,channel_id), UNIQUE(project_id,device_id,channel_id),
    UNIQUE(project_id,channel_id,standard_code),
    FOREIGN KEY(project_id,device_id) REFERENCES iot_device
);
CREATE UNIQUE INDEX iot_live_slot ON iot_device_channel(project_id,device_id,standard_code) WHERE retired_at IS NULL;
CREATE TABLE iot_wire_channel (
    project_id text NOT NULL, device_id text NOT NULL, wire_code text NOT NULL, channel_id uuid NOT NULL, evidence text NOT NULL,
    PRIMARY KEY(project_id,device_id,wire_code), UNIQUE(project_id,device_id,wire_code,channel_id),
    FOREIGN KEY(project_id,device_id,channel_id) REFERENCES iot_device_channel(project_id,device_id,channel_id),
    CHECK(wire_code<>'' AND evidence<>'')
);
ALTER TABLE iot_device_channel ADD CONSTRAINT iot_current_wire
    FOREIGN KEY(project_id,device_id,wire_code,channel_id)
    REFERENCES iot_wire_channel(project_id,device_id,wire_code,channel_id);

-- 锁定一个候选或过往修订使用的定义。升级后通过原产品版本仍可还原测量项及字典。
CREATE TABLE iot_channel_revision (
    project_id text NOT NULL, channel_id uuid NOT NULL, revision bigint NOT NULL CHECK(revision>0),
    product_id text NOT NULL, product_ver text NOT NULL, standard_code text NOT NULL, point_id text NOT NULL,
    device_id text NOT NULL, wire_code text NOT NULL, effective_template_id text NOT NULL, effective_template_ver text NOT NULL,
    state text NOT NULL CHECK(state IN ('draft','enabled','closed','cancelled')),
    PRIMARY KEY(project_id,channel_id,revision),
    UNIQUE(project_id,channel_id,revision,device_id,wire_code,point_id),
    FOREIGN KEY(project_id,device_id,wire_code,channel_id) REFERENCES iot_wire_channel(project_id,device_id,wire_code,channel_id),
    FOREIGN KEY(project_id,channel_id,standard_code) REFERENCES iot_device_channel(project_id,channel_id,standard_code),
    FOREIGN KEY(project_id,product_id,product_ver,standard_code) REFERENCES iot_standard_channel,
    FOREIGN KEY(project_id,point_id) REFERENCES facility,
    FOREIGN KEY(project_id,effective_template_id,effective_template_ver) REFERENCES config_version
);
CREATE UNIQUE INDEX iot_one_draft ON iot_channel_revision(project_id,channel_id) WHERE state='draft';
CREATE UNIQUE INDEX iot_one_enabled ON iot_channel_revision(project_id,channel_id) WHERE state='enabled';
CREATE TABLE iot_trial_receipt (
    project_id text NOT NULL, receipt_id uuid NOT NULL DEFAULT gen_random_uuid(), channel_id uuid NOT NULL, revision bigint NOT NULL,
    input_sha256 text NOT NULL, config_sha256 text NOT NULL, source text NOT NULL, outcome text NOT NULL,
    actor text NOT NULL, created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(project_id,receipt_id), FOREIGN KEY(project_id,channel_id,revision) REFERENCES iot_channel_revision,
    CHECK (input_sha256 ~ '^[0-9a-f]{64}$' AND config_sha256 ~ '^[0-9a-f]{64}$'),
    CHECK(source IN ('sample','field_file','gateway')), CHECK(outcome IN ('passed','failed'))
);
-- 同一条区间同时供新旧读取；避免维护两套起止时间。未签认行的两列均为空。
ALTER TABLE channel_binding ADD COLUMN channel_id uuid, ADD COLUMN binding_revision bigint,
    ADD CHECK ((channel_id IS NULL) = (binding_revision IS NULL)),
    ADD FOREIGN KEY(project_id,channel_id,binding_revision,device_id,channel,point_id)
        REFERENCES iot_channel_revision(project_id,channel_id,revision,device_id,wire_code,point_id);
CREATE UNIQUE INDEX iot_one_revision_interval ON channel_binding(project_id,channel_id,binding_revision) WHERE channel_id IS NOT NULL;
CREATE UNIQUE INDEX iot_current_instance ON channel_binding(project_id,channel_id) WHERE channel_id IS NOT NULL AND valid_to IS NULL;
-- 区间无重叠由共用的通道事务锁 + 同事务范围检查保证；详见操作契约。未重建既有主键。
ALTER TABLE observation ADD COLUMN channel_id uuid, ADD COLUMN binding_revision bigint,
    ADD CHECK ((channel_id IS NULL) = (binding_revision IS NULL)),
    ADD FOREIGN KEY(project_id,channel_id,binding_revision,device_id,channel,point_id)
        REFERENCES iot_channel_revision(project_id,channel_id,revision,device_id,wire_code,point_id);
CREATE INDEX iot_observation_source_time ON observation(project_id,channel_id,sampled_at) WHERE channel_id IS NOT NULL;
