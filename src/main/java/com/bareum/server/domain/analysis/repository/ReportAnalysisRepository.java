package com.bareum.server.domain.analysis.repository;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

import com.bareum.server.domain.analysis.entity.ReportAnalysis;

import jakarta.persistence.LockModeType;

public interface ReportAnalysisRepository extends Repository<ReportAnalysis, Long> {
	ReportAnalysis save(ReportAnalysis analysis);

	@Query("""
			select a.id as analysisId, a.content.report.id as reportId, a.deletedAt as deletedAt
			from ReportAnalysis a where a.requestKey = :requestKey
			""")
	Optional<PreviousRequest> findPreviousRequest(UUID requestKey);

	@Query("""
			select count(a) > 0 from ReportAnalysis a
			where a.content.report.member.id = :memberId and a.status in (PENDING, PROCESSING)
			""")
	boolean hasActiveAnalysis(long memberId);

	@Query("""
			select count(a) > 0 from ReportAnalysis a
			where a.content.id = :contentId and a.status = SUCCEEDED and a.deletedAt is null
			""")
	boolean hasVisibleSuccess(long contentId);

	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("""
			select a from ReportAnalysis a
			join a.content c join c.report upload
			where a.id = :analysisId and upload.member.id = :memberId and upload.deletedAt is null
			""")
	Optional<ReportAnalysis> findOwnedForUpdate(long memberId, long analysisId);

	@Query("""
			select a as analysis, upload.id as reportId, result.id as resultReportId
			from ReportAnalysis a join a.content c join c.report upload
			left join AnalysisResultReport result on result.reportAnalysis = a
			where a.id = :analysisId and upload.member.id = :memberId and a.deletedAt is null
			  and upload.deletedAt is null and upload.intakeCancelledAt is null
			""")
	Optional<OwnedResult> findOwnedResult(long memberId, long analysisId);

	interface OwnedResult {
		ReportAnalysis getAnalysis();
		long getReportId();
		Long getResultReportId();
	}

	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select a from ReportAnalysis a where a.id = :analysisId")
	Optional<ReportAnalysis> findForProgressUpdate(long analysisId);

	@Modifying
	@Query(value = """
			insert into analysis_progress_event (analysis_id, event_id) values (:analysisId, :eventId)
			on conflict (analysis_id, event_id) do nothing
			""", nativeQuery = true)
	int recordProgressEventIfNew(long analysisId, UUID eventId);

	interface PreviousRequest {
		long getAnalysisId();
		long getReportId();
		Instant getDeletedAt();
	}
}
