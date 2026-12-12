-- 草稿修订独立于发布代次，重置并重新创建也不能复用旧编号。
CREATE SEQUENCE project_draft_revision;
ALTER TABLE project_setup_draft ADD COLUMN draft_revision bigint NOT NULL DEFAULT nextval('project_draft_revision');
ALTER SEQUENCE project_draft_revision OWNED BY project_setup_draft.draft_revision;

CREATE TABLE flood_run_summary (
    project_id text NOT NULL,
    run_id text NOT NULL,
    asset_id text NOT NULL,
    version text NOT NULL,
    PRIMARY KEY (project_id,run_id),
    FOREIGN KEY (project_id,run_id) REFERENCES business_run(project_id,run_id),
    FOREIGN KEY (project_id,asset_id,version) REFERENCES asset_version(project_id,asset_id,version)
);
INSERT INTO flood_run_summary
SELECT r.project_id,r.run_id,a.asset_id,a.version FROM business_run r
JOIN asset_version a ON a.project_id=r.project_id AND a.asset_id=r.run_id || '-SUMMARY'
WHERE r.service_id='FLOOD-GRID-ANALYSIS' AND a.version='1' AND a.media_type='text/csv';
