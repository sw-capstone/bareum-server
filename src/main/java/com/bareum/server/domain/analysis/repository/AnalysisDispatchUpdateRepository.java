package com.bareum.server.domain.analysis.repository;

import java.time.Instant;
import java.util.UUID;

import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import com.bareum.server.domain.analysis.entity.AnalysisDispatch;
import com.bareum.server.domain.analysis.enums.AnalysisDispatchAction;

public interface AnalysisDispatchUpdateRepository extends Repository<AnalysisDispatch, Long> {
	@Modifying
	@Query("delete from AnalysisDispatch d where d.analysisId = :analysisId")
	void removeFinishedDispatch(long analysisId);

	@Modifying
	@Query("delete from AnalysisDispatch d where d.analysisId = :analysisId and d.leaseToken = :token")
	int removeFinishedClaim(long analysisId, UUID token);

	@Modifying
	@Query("""
			update AnalysisDispatch d
			set d.nextAction = com.bareum.server.domain.analysis.enums.AnalysisDispatchAction.CHECK_PROGRESS,
			    d.nextAttemptAt = :nextCheck, d.lastError = null, d.leaseToken = null
			where d.analysisId = :analysisId
			""")
	int scheduleProgressCheck(long analysisId, Instant nextCheck);

	// 콜백이나 다음 워커가 선점을 해제한 뒤 도착한 응답은 반영하지 않는다.
	@Modifying
	@Query("""
			update AnalysisDispatch d
			set d.nextAction = :nextAction, d.nextAttemptAt = :nextAttempt, d.lastError = :error, d.leaseToken = null
			where d.analysisId = :analysisId and d.leaseToken = :token
			  and d.nextAction = :claimedAction
			  and exists (select a.id from ReportAnalysis a where a.id = d.analysisId
			              and a.aiFinishedAt is null and a.deletedAt is null
			              and a.content.report.deletedAt is null and a.content.report.intakeCancelledAt is null
			              and ((d.nextAction = CHECK_ACCEPTANCE and a.status = PENDING)
			                   or (d.nextAction = CHECK_PROGRESS and a.status = PROCESSING)))
			""")
	int finishClaim(
		@Param("analysisId") long analysisId,
		@Param("token") UUID token,
		@Param("claimedAction") AnalysisDispatchAction claimedAction,
		@Param("nextAction") AnalysisDispatchAction nextAction,
		@Param("nextAttempt") Instant nextAttempt,
		@Param("error") String error
	);
}
