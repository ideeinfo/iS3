ALTER TABLE iot_product
  ADD COLUMN template_id TEXT,
  ADD COLUMN template_ver TEXT,
  ADD CONSTRAINT iot_product_template_pair CHECK ((template_id IS NULL) = (template_ver IS NULL)),
  ADD CONSTRAINT iot_product_template_ref FOREIGN KEY (project_id, template_id, template_ver)
    REFERENCES config_version (project_id, config_id, version);

-- Recover unambiguous rules from products that predate independent template publication.
WITH legacy AS (
  SELECT project_id, spec_json::jsonb->'template' AS rule FROM iot_product
), candidates AS (
  SELECT project_id, rule->>'templateId' AS id, rule->>'version' AS version, min(rule::text) AS body
  FROM legacy
  WHERE jsonb_typeof(rule) = 'object' AND rule->>'templateId' <> '' AND rule->>'version' <> ''
    AND rule ?& ARRAY['field','sourceUnit','targetUnit','factor','offset','timeField']
  GROUP BY project_id, rule->>'templateId', rule->>'version'
  HAVING count(DISTINCT rule) = 1
)
INSERT INTO config_version (project_id, config_id, version, kind, state, config_json)
SELECT project_id, id, version, 'iotTemplate', 'published', body FROM candidates
ON CONFLICT (project_id, config_id, version) DO NOTHING;

UPDATE iot_product AS product
SET template_id = template.config_id, template_ver = template.version
FROM config_version AS template
WHERE template.project_id = product.project_id AND template.kind = 'iotTemplate' AND template.state = 'published'
  AND template.config_id = product.spec_json::jsonb->'template'->>'templateId'
  AND template.version = product.spec_json::jsonb->'template'->>'version'
  AND template.config_json::jsonb = product.spec_json::jsonb->'template';

ALTER TABLE channel_binding
  ADD COLUMN product_id TEXT,
  ADD COLUMN product_ver TEXT,
  ADD CONSTRAINT channel_binding_product_pair CHECK ((product_id IS NULL) = (product_ver IS NULL)),
  ADD CONSTRAINT channel_binding_product_ref FOREIGN KEY (project_id, product_id, product_ver)
    REFERENCES iot_product (project_id, product_id, version);

-- Spatial bindings already carry a verified product reference for the same active channel.
UPDATE channel_binding AS channel
SET product_id = binding.product_id, product_ver = binding.product_ver
FROM twin_iot_unified_binding AS binding
JOIN iot_product AS product ON product.project_id = binding.project_id
  AND product.product_id = binding.product_id AND product.version = binding.product_ver
WHERE channel.project_id = binding.project_id AND channel.device_id = binding.device_id
  AND channel.channel = binding.channel_code AND channel.point_id = binding.point_id
  AND channel.valid_to IS NULL AND binding.status = 'active'
  AND channel.template_id = product.template_id AND channel.template_ver = product.template_ver;
