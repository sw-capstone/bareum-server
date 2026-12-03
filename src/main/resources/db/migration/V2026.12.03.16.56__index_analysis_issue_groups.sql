ALTER TABLE issue_group ADD COLUMN source_index integer CHECK (source_index >= 0);
CREATE UNIQUE INDEX uk_issue_group_snapshot_index ON issue_group (report_analysis_id, source_index)
    WHERE source_index IS NOT NULL;
