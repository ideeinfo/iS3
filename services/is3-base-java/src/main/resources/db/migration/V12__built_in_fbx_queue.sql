-- 已在外部供应商等待区排队的作业，仅将内置 FBX 转入本地转换器。
UPDATE work_queue q SET kind='model.fbx'
FROM model_job m WHERE m.project_id=q.project_id AND m.job_id=q.job_id
    AND q.kind='model.convert' AND m.engine_mode='builtin' AND lower(m.source_format)='fbx'
    AND q.state='queued' AND m.state='queued';
