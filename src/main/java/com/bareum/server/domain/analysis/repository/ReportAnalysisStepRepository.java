package com.bareum.server.domain.analysis.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

import com.bareum.server.domain.analysis.entity.ReportAnalysisStep;
import com.bareum.server.domain.analysis.enums.AnalysisStepCode;

public interface ReportAnalysisStepRepository extends Repository<ReportAnalysisStep, Long> {
	ReportAnalysisStep save(ReportAnalysisStep step);

	@Query("""
			select s from ReportAnalysisStep s join s.reportAnalysis a join a.content c join c.report r
			where a.id = :analysisId and a.deletedAt is null and r.deletedAt is null and r.intakeCancelledAt is null
			""")
	List<ReportAnalysisStep> findActiveSteps(long analysisId);

	@Query("""
			select a.id as analysisId, s.retryCount as retryCount from ReportAnalysisStep s join s.reportAnalysis a
			where s.stepCode = REPORT_GENERATION and s.status = PROCESSING and a.status = PROCESSING
			  and a.aiFinishedAt is not null and a.deletedAt is null
			  and a.content.report.deletedAt is null and a.content.report.intakeCancelledAt is null
			order by s.id limit 1
			""")
	Optional<GenerationAttempt> findNextReportGeneration();

	interface GenerationAttempt {
		long getAnalysisId();
		int getRetryCount();
	}

	@Query("""
			select s from ReportAnalysisStep s join s.reportAnalysis a join a.content c join c.report r
			where a.id = :analysisId and s.stepCode = :stepCode and a.deletedAt is null
			  and r.deletedAt is null and r.intakeCancelledAt is null
			""")
	Optional<ReportAnalysisStep> findActiveReportStep(long analysisId, AnalysisStepCode stepCode);
}
