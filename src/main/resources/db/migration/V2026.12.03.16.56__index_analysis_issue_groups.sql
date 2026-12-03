ALTER TABLE issue_group ADD COLUMN source_index integer CHECK (source_index >= 0);
CREATE UNIQUE INDEX uk_issue_group_snapshot_index ON issue_group (report_analysis_id, source_index)
    WHERE source_index IS NOT NULL;

-- 기존 종료 결과에도 고정 ID를 발급한다. 한 문장의 카드가 여러 조각이면 첫 위치를 사용한다.
WITH cards AS (
    SELECT a.id AS analysis_id, (entry.ordinality - 1)::integer AS source_index,
           entry.card->>'scope' AS scope, lower(entry.card->>'targetId') AS target_id
    FROM report_analysis a
    CROSS JOIN LATERAL jsonb_array_elements(a.ai_issue_groups) WITH ORDINALITY entry(card, ordinality)
    WHERE a.status <> 'CANCELLED'
)
INSERT INTO issue_group (report_analysis_id, source_index, scope, target_id)
SELECT analysis_id, min(source_index), scope, target_id
FROM cards
WHERE (scope = 'DOCUMENT' AND target_id IS NULL)
   OR (scope IN ('SECTION','PARAGRAPH','SENTENCE')
       AND target_id ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$')
GROUP BY analysis_id, scope, target_id, CASE WHEN scope <> 'SENTENCE' THEN source_index END;
