package com.bareum.server.domain.analysis.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import com.bareum.server.domain.analysis.entity.ReportAnalysis;
import com.bareum.server.domain.analysis.enums.AnalysisDispatchAction;
import com.bareum.server.domain.analysis.progress.AnalysisProgressChanged;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;

@Repository
@RequiredArgsConstructor
public class AnalysisDispatchRepository {
	private final ApplicationEventPublisher events;
	private final JdbcTemplate jdbc;
	private final EntityManager entityManager;
	private final AnalysisDispatchUpdateRepository updates;

	// AI 서버에 보낼 분석 작업 등록
	public void enqueue(long analysisId) {
		jdbc.update("insert into analysis_dispatch (analysis_id) values (?)", analysisId);
	}

	// 워커가 DB에서 작업 한 건 선점했을 때 claim()이 돌려주는 레코드
	public record Job(
		long analysisId,
		AnalysisDispatchAction action,
		int attempt,
		UUID token
	) {
		public AnalysisDispatchAction claimedAction() {
			return action == AnalysisDispatchAction.SUBMIT ? AnalysisDispatchAction.CHECK_ACCEPTANCE : action;
		}
	}

	// 작업 선택과 선점을 한 문장으로 처리한다. 진행 조회는 전송 시도 횟수에서 제외한다.
	public Optional<Job> claim(Instant now, Instant leaseUntil) {
		var token = UUID.randomUUID();
		// 선점 직후 재시작해도 다음 워커는 POST의 도착 여부부터 확인한다.
		return jdbc
				.query("""
						with candidate as (
						    select d.analysis_id, d.next_action from analysis_dispatch d
						    join report_analysis a on a.id = d.analysis_id
						    join report_content c on c.id = a.content_id
						    join report r on r.id = c.report_id
						    where d.next_attempt_at <= ? and a.deleted_at is null and a.ai_finished_at is null
						      and ((d.next_action in ('SUBMIT', 'CHECK_ACCEPTANCE') and a.status = 'PENDING')
						           or (d.next_action = 'CHECK_PROGRESS' and a.status = 'PROCESSING'))
						      and r.deleted_at is null and r.intake_cancelled_at is null
						    order by d.next_attempt_at, d.analysis_id limit 1 for update of d skip locked
						)
						update analysis_dispatch d set lease_token = ?, next_attempt_at = ?,
						    next_action = case when candidate.next_action = 'SUBMIT' then 'CHECK_ACCEPTANCE'
						                       else candidate.next_action end,
						    attempt_count = d.attempt_count + case when candidate.next_action = 'CHECK_PROGRESS' then 0 else 1 end
						from candidate where d.analysis_id = candidate.analysis_id
						returning d.analysis_id, candidate.next_action, d.attempt_count
						""",
						(rs, row) -> new Job(rs.getLong(1),
								AnalysisDispatchAction.valueOf(rs.getString(2)),
								rs.getInt(3), token),
						Timestamp.from(now), token, Timestamp.from(leaseUntil))
				.stream()
				.findFirst();
	}

	// AI에 보낼 JSON 생성 - 분석 ID, 보고서 ID, 유형, 규칙 및 프롬프트 버전, 파싱 분문을 하나의 JSON으로 조립
	public Optional<String> submission(Job job) {
		return jdbc.query("""
				select jsonb_build_object('analysisId', a.id, 'reportId', r.id, 'reportType', r.report_type,
				    'rulesetVersion', a.ruleset_version, 'promptVersion', a.prompt_version, 'content', c.content)::text
				from analysis_dispatch d join report_analysis a on a.id = d.analysis_id
				join report_content c on c.id = a.content_id join report r on r.id = c.report_id
				where d.analysis_id = ? and d.lease_token = ? and d.next_action = 'CHECK_ACCEPTANCE'
				  and a.status = 'PENDING' and a.deleted_at is null
				  and r.deleted_at is null and r.intake_cancelled_at is null
				""", (rs, row) -> rs.getString(1), job.analysisId(), job.token()).stream().findFirst();
	}

	// AI 접수가 확인되면 다음 행동을 CHECK_PROGRESS로 저장
	@Transactional
	public void accepted(Job job, Instant now, Instant nextCheck) {
		var analysis = entityManager.find(ReportAnalysis.class, job.analysisId(), LockModeType.PESSIMISTIC_WRITE);
		if (analysis != null && analysis.getDeletedAt() == null
				&& finish(job, AnalysisDispatchAction.CHECK_PROGRESS, nextCheck, null)) {
			analysis.start(now);
			events.publishEvent(new AnalysisProgressChanged(analysis));
		}
	}

	// 접수 확인 또는 진행 조회를 같은 종류의 GET으로 다시 예약한다.
	@Transactional
	public void retry(Job job, Instant nextAttempt, String error) {
		finish(job, job.claimedAction(), nextAttempt, error);
	}

	// 자동 처리 멈춰야 하면 REVIEW_REQUIRED와 오류 사유를 저장. 분석 자체를 FAILED로 바꾸지는 않음
	@Transactional
	public boolean requireReview(Job job, Instant now, String error) {
		return finish(job, AnalysisDispatchAction.REVIEW_REQUIRED, now, error);
	}

	private boolean finish(Job job, AnalysisDispatchAction nextAction, Instant nextAttempt, String error) {
		return updates.finishClaim(job.analysisId(), job.token(), job.claimedAction(), nextAction, nextAttempt,
				error) == 1;
	}
}
