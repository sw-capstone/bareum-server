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

	@Query(value = """
			select a.id as "analysisId", c.report_id as "reportId", a.deleted_at as "deletedAt",
			       req.retry_source_id as "retrySourceId"
			from analysis_request req join report_analysis a on a.id = req.analysis_id
			join report_content c on c.id = a.content_id where req.request_key = :requestKey
			""", nativeQuery = true)
	Optional<PreviousRequest> findPreviousRequest(UUID requestKey);

	@Modifying
	@Query(value = """
			insert into analysis_request (request_key, retry_source_id, analysis_id)
			values (:requestKey, :sourceId, :resultId) on conflict (request_key) do nothing
			""", nativeQuery = true)
	int recordRequest(UUID requestKey, Long sourceId, long resultId);

	@Query("""
			select count(a) > 0 from ReportAnalysis a
			where a.content.report.member.id = :memberId and a.status in (PENDING, PROCESSING)
			""")
	boolean hasActiveAnalysis(long memberId);

	@Query("""
			select count(a) > 0 from ReportAnalysis a where a.content.report.id = :reportId
			    and (a.status in (PENDING, PROCESSING) or exists (
			        select s.id from ReportAnalysisStep s where s.reportAnalysis = a
			            and s.stepCode = REPORT_GENERATION and s.status = PROCESSING))
			""")
	boolean hasUnfinishedWorkForReport(long reportId);

	@Modifying
	@Query("""
			update ReportAnalysis a set a.deletedAt = :now, a.updatedAt = :now
			where a.deletedAt is null and a.content.id in
			    (select c.id from ReportContent c where c.report.id = :reportId)
			""")
	void softDeleteForReport(long reportId, Instant now);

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

	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("""
			select a from ReportAnalysis a join a.content c join c.report r
			where a.id = :analysisId and r.member.id = :memberId and a.deletedAt is null
			  and r.deletedAt is null and r.intakeCancelledAt is null
			""")
	Optional<ReportAnalysis> findVisibleOwnedForUpdate(long memberId, long analysisId);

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
		Long getRetrySourceId();
		long getAnalysisId();
		long getReportId();
		Instant getDeletedAt();
	}
}
