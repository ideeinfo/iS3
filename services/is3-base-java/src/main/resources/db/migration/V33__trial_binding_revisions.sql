-- 试采通道没有标准通道 UUID，独立编号，保留标准通道的成对约束与外键。
ALTER TABLE channel_binding ADD COLUMN trial_revision bigint;
ALTER TABLE observation ADD COLUMN trial_revision bigint, ADD COLUMN binding_inferred boolean NOT NULL DEFAULT false;

-- 在 Flyway 同一事务的排他锁内仅补来源列，归档工程仍须在迁移完成前恢复写保护。
ALTER TABLE channel_binding DISABLE TRIGGER project_active_before_write;
ALTER TABLE observation DISABLE TRIGGER project_active_before_write;
WITH numbered AS (
    SELECT project_id,device_id,channel,valid_from,
           row_number() OVER (PARTITION BY project_id,device_id,channel ORDER BY valid_from::timestamptz,valid_from) AS rev
    FROM channel_binding WHERE channel_id IS NULL
)
UPDATE channel_binding b SET trial_revision=n.rev FROM numbered n
WHERE (b.project_id,b.device_id,b.channel,b.valid_from)=(n.project_id,n.device_id,n.channel,n.valid_from);

-- 仅在通道、测点、模板和采样有效期唯一吻合时确认来源，历史歧义保留为空。
WITH matched AS (
    SELECT o.project_id,o.device_id,o.channel,o.sampled_at,o.seq,b.trial_revision,b.channel_id,b.binding_revision,
           count(*) OVER (PARTITION BY o.project_id,o.device_id,o.channel,o.sampled_at,o.seq) AS matches
    FROM observation o JOIN channel_binding b
      USING (project_id,device_id,channel,point_id,template_id,template_ver)
    WHERE o.channel_id IS NULL AND o.sampled_at >= b.valid_from::timestamptz
      AND (b.valid_to IS NULL OR o.sampled_at < b.valid_to::timestamptz)
)
UPDATE observation o SET trial_revision=m.trial_revision,channel_id=m.channel_id,
    binding_revision=m.binding_revision,binding_inferred=true FROM matched m
WHERE m.matches=1 AND (o.project_id,o.device_id,o.channel,o.sampled_at,o.seq)=
    (m.project_id,m.device_id,m.channel,m.sampled_at,m.seq);

ALTER TABLE channel_binding ENABLE TRIGGER project_active_before_write;
ALTER TABLE observation ENABLE TRIGGER project_active_before_write;
ALTER TABLE channel_binding ADD CONSTRAINT trial_channel_source CHECK (
    (channel_id IS NULL AND trial_revision IS NOT NULL AND trial_revision>0)
    OR (channel_id IS NOT NULL AND trial_revision IS NULL)
), ADD UNIQUE(project_id,device_id,channel,trial_revision),
   ADD UNIQUE(project_id,device_id,channel,trial_revision,point_id,template_id,template_ver);
ALTER TABLE observation ADD CHECK (trial_revision IS NULL OR channel_id IS NULL),
    ADD FOREIGN KEY(project_id,device_id,channel,trial_revision,point_id,template_id,template_ver)
    REFERENCES channel_binding(project_id,device_id,channel,trial_revision,point_id,template_id,template_ver);

-- 激活服务在同一事务中先锁通道。旧镜像回退后写入同样由数据库分配版本。
CREATE FUNCTION assign_trial_binding_revision() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.channel_id IS NULL THEN
        SELECT COALESCE(max(trial_revision),0)+1 INTO NEW.trial_revision FROM channel_binding
        WHERE project_id=NEW.project_id AND device_id=NEW.device_id AND channel=NEW.channel;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trial_binding_before_insert BEFORE INSERT ON channel_binding
    FOR EACH ROW EXECUTE FUNCTION assign_trial_binding_revision();

CREATE FUNCTION pin_trial_observation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.channel_id IS NULL THEN
        SELECT CASE WHEN count(*)=1 THEN min(trial_revision) END INTO NEW.trial_revision
        FROM channel_binding b WHERE b.project_id=NEW.project_id AND b.device_id=NEW.device_id
          AND b.channel=NEW.channel AND b.point_id=NEW.point_id AND b.template_id=NEW.template_id
          AND b.template_ver=NEW.template_ver AND b.channel_id IS NULL
          AND NEW.sampled_at>=b.valid_from::timestamptz AND (b.valid_to IS NULL OR NEW.sampled_at<b.valid_to::timestamptz);
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trial_observation_before_insert BEFORE INSERT ON observation
    FOR EACH ROW EXECUTE FUNCTION pin_trial_observation();
