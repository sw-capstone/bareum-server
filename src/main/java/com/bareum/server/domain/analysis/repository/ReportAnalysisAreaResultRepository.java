package com.bareum.server.domain.analysis.repository;

import java.math.BigDecimal;
import java.util.List;

import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

import com.bareum.server.domain.analysis.entity.ReportAnalysisAreaResult;
import com.bareum.server.domain.analysis.enums.AnalysisAreaCode;

public interface ReportAnalysisAreaResultRepository extends Repository<ReportAnalysisAreaResult, Long> {
	ReportAnalysisAreaResult save(ReportAnalysisAreaResult areaResult);

	@Query("""
			select r.areaCode as areaCode, r.deductionScore as deductionScore
			from ReportAnalysisAreaResult r where r.reportAnalysis.id = :analysisId
			""")
	List<AreaDeduction> findDeductions(long analysisId);

	interface AreaDeduction {
		AnalysisAreaCode getAreaCode();
		BigDecimal getDeductionScore();
	}
}
