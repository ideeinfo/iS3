-- 扩展属性和业务数据固定引用已发布的字典版本，后续字典发布不会解释旧记录。
CREATE TABLE object_dictionary_attributes (
    project_id TEXT NOT NULL,
    object_id TEXT NOT NULL,
    dict_code TEXT NOT NULL,
    dict_version TEXT NOT NULL,
    values_json JSONB NOT NULL CHECK (jsonb_typeof(values_json) = 'object'),
    PRIMARY KEY (project_id, object_id),
    FOREIGN KEY (project_id, object_id) REFERENCES facility ON DELETE CASCADE,
    FOREIGN KEY (project_id, dict_code, dict_version) REFERENCES meta_dict
);

CREATE TABLE business_dataset (
    project_id TEXT NOT NULL REFERENCES project,
    dataset_id TEXT NOT NULL,
    label TEXT NOT NULL,
    label_en TEXT,
    dict_code TEXT NOT NULL,
    dict_version TEXT NOT NULL,
    created_by TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (project_id, dataset_id),
    FOREIGN KEY (project_id, dict_code, dict_version) REFERENCES meta_dict
);

CREATE TABLE business_data_row (
    project_id TEXT NOT NULL,
    dataset_id TEXT NOT NULL,
    row_id UUID NOT NULL,
    object_id TEXT NOT NULL,
    revision BIGINT NOT NULL DEFAULT 1 CHECK (revision > 0),
    values_json JSONB NOT NULL CHECK (jsonb_typeof(values_json) = 'object'),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    deleted_at TIMESTAMPTZ,
    PRIMARY KEY (project_id, dataset_id, row_id),
    FOREIGN KEY (project_id, dataset_id) REFERENCES business_dataset,
    FOREIGN KEY (project_id, object_id) REFERENCES facility
);

CREATE INDEX idx_business_data_rows_lookup
    ON business_data_row (project_id, dataset_id, object_id, created_at DESC, row_id)
    WHERE deleted_at IS NULL;
CREATE INDEX idx_business_data_rows_by_object
    ON business_data_row (project_id, object_id, dataset_id) WHERE deleted_at IS NULL;

CREATE TABLE business_dataset_import (
    project_id TEXT NOT NULL,
    dataset_id TEXT NOT NULL,
    object_id TEXT NOT NULL,
    input_sha256 TEXT NOT NULL CHECK (input_sha256 ~ '^[0-9a-f]{64}$'),
    accepted_rows INTEGER NOT NULL CHECK (accepted_rows > 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (project_id, dataset_id, object_id, input_sha256),
    FOREIGN KEY (project_id, dataset_id) REFERENCES business_dataset,
    FOREIGN KEY (project_id, object_id) REFERENCES facility
);
