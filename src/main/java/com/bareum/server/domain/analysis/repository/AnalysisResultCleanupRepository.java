package com.bareum.server.domain.analysis.repository;

import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

import com.bareum.server.domain.analysis.entity.ReportAnalysis;

public interface AnalysisResultCleanupRepository extends Repository<ReportAnalysis, Long> {
	@Modifying
	@Query("delete from IssueGroup g where g.reportAnalysis.id = :analysisId")
	void deleteIssueGroups(long analysisId);

	@Modifying
	@Query("delete from ReportAnalysisAreaResult r where r.reportAnalysis.id = :analysisId")
	void deleteAreaResults(long analysisId);

	@Modifying
	@Query("delete from AnalysisResultReport r where r.reportAnalysis.id = :analysisId")
	void deleteResultReport(long analysisId);
}
