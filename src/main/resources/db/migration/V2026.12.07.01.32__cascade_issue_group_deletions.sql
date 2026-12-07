ALTER TABLE issue
    DROP CONSTRAINT issue_issue_group_id_fkey,
    ADD CONSTRAINT issue_issue_group_id_fkey FOREIGN KEY (issue_group_id)
        REFERENCES issue_group (id) ON DELETE CASCADE;

ALTER TABLE issue_suggestion
    DROP CONSTRAINT fk_issue_suggestion_group,
    ADD CONSTRAINT fk_issue_suggestion_group FOREIGN KEY (issue_group_id)
        REFERENCES issue_group (id) ON DELETE CASCADE;

ALTER TABLE issue_evidence
    DROP CONSTRAINT issue_evidence_issue_id_fkey,
    ADD CONSTRAINT issue_evidence_issue_id_fkey FOREIGN KEY (issue_id)
        REFERENCES issue (id) ON DELETE CASCADE;
