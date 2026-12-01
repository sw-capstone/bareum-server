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
	@Query("""
			update AnalysisDispatch d
			set d.nextAction = com.bareum.server.domain.analysis.enums.AnalysisDispatchAction.CHECK_PROGRESS,
			    d.nextAttemptAt = :nextCheck, d.lastError = null, d.leaseToken = null
			where d.analysisId = :analysisId
			""")
	int scheduleProgressCheck(long analysisId, Instant nextCheck);

	// 현재 선점 토큰이 일치하고, 분석이 여전히 PENDING일 때만 다음 행동, 다음 식가, 오류 사유, 토큰 해제를 한 번의 UPDATE로 반영
	@Modifying
	@Query("""
			update AnalysisDispatch d
			set d.nextAction = :nextAction, d.nextAttemptAt = :nextAttempt, d.lastError = :error, d.leaseToken = null
			where d.analysisId = :analysisId and d.leaseToken = :token
			  and d.nextAction = com.bareum.server.domain.analysis.enums.AnalysisDispatchAction.CHECK_ACCEPTANCE
			  and exists (select a.id from ReportAnalysis a where a.id = d.analysisId
			              and a.status = com.bareum.server.domain.analysis.enums.AnalysisStatus.PENDING)
			""")
	int finishClaim(
		@Param("analysisId") long analysisId,
		@Param("token") UUID token,
		@Param("nextAction") AnalysisDispatchAction nextAction,
		@Param("nextAttempt") Instant nextAttempt,
		@Param("error") String error
	);
}
