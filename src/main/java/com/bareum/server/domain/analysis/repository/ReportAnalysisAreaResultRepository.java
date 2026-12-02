package com.bareum.server.domain.analysis.repository;

import org.springframework.data.repository.Repository;

import com.bareum.server.domain.analysis.entity.ReportAnalysisAreaResult;

public interface ReportAnalysisAreaResultRepository extends Repository<ReportAnalysisAreaResult, Long> {
	ReportAnalysisAreaResult save(ReportAnalysisAreaResult areaResult);
}
