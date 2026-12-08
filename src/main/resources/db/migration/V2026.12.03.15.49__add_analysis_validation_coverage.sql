ALTER TABLE report_analysis
    ADD COLUMN total_checks INTEGER,
    ADD COLUMN evaluated_checks INTEGER,
    ADD COLUMN undetermined_checks INTEGER,
    ADD CONSTRAINT ck_report_analysis_validation_coverage CHECK (
        (total_checks IS NULL AND evaluated_checks IS NULL AND undetermined_checks IS NULL)
        OR (total_checks IS NOT NULL AND evaluated_checks IS NOT NULL AND undetermined_checks IS NOT NULL
            AND evaluated_checks >= 0 AND undetermined_checks >= 0
            AND evaluated_checks::bigint + undetermined_checks <= total_checks)
    );
