package com.bareum.server.domain.analysis.repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.transaction.annotation.Transactional;

import com.bareum.server.domain.analysis.entity.ReportAnalysisStep;
import com.bareum.server.domain.analysis.enums.AnalysisStatus;
import com.bareum.server.domain.analysis.enums.AnalysisStepCode;
import com.bareum.server.domain.analysis.enums.AnalysisStepStatus;

public interface ReportAnalysisStepRepository extends Repository<ReportAnalysisStep, Long> {
	ReportAnalysisStep save(ReportAnalysisStep step);

	@Transactional(readOnly = true)
	@Query("""
			select a.progressVersion as version, a.status as analysisStatus,
			       a.failureCode as analysisFailureCode, a.failureReason as analysisFailureReason,
			       s.stepCode as stepCode, s.status as stepStatus,
			       s.failureCode as stepFailureCode, s.failureReason as stepFailureReason
			from ReportAnalysis a join a.content c join c.report r
			left join ReportAnalysisStep s on s.reportAnalysis = a
			where a.id = :analysisId and r.member.id = :memberId and a.deletedAt is null
			  and r.deletedAt is null and r.intakeCancelledAt is null
			""")
	List<StatusRow> findOwnedStatus(long memberId, long analysisId);

	interface StatusRow {
		long getVersion();
		AnalysisStatus getAnalysisStatus();
		String getAnalysisFailureCode();
		String getAnalysisFailureReason();
		AnalysisStepCode getStepCode();
		AnalysisStepStatus getStepStatus();
		String getStepFailureCode();
		String getStepFailureReason();
	}

	@Query("""
			select s from ReportAnalysisStep s join s.reportAnalysis a join a.content c join c.report r
			where a.id = :analysisId and a.deletedAt is null and r.deletedAt is null and r.intakeCancelledAt is null
			""")
	List<ReportAnalysisStep> findActiveSteps(long analysisId);

	@Query("""
			select a.id as analysisId, s.retryCount as retryCount, s.generationRequestKey as generationRequestKey
			from ReportAnalysisStep s join s.reportAnalysis a
			where s.stepCode = REPORT_GENERATION and s.status = PROCESSING and a.status = PROCESSING
			  and a.aiFinishedAt is not null and a.deletedAt is null
			  and a.content.report.deletedAt is null and a.content.report.intakeCancelledAt is null
			order by s.id limit 1
			""")
	Optional<GenerationAttempt> findNextReportGeneration();

	interface GenerationAttempt {
		long getAnalysisId();
		int getRetryCount();
		UUID getGenerationRequestKey();
	}

	@Query("""
			select s from ReportAnalysisStep s join s.reportAnalysis a join a.content c join c.report r
			where a.id = :analysisId and s.stepCode = :stepCode and a.deletedAt is null
			  and r.deletedAt is null and r.intakeCancelledAt is null
			""")
	Optional<ReportAnalysisStep> findActiveReportStep(long analysisId, AnalysisStepCode stepCode);
}
