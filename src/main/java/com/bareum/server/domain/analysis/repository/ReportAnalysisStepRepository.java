package com.bareum.server.domain.analysis.repository;

import org.springframework.data.repository.Repository;

import com.bareum.server.domain.analysis.entity.ReportAnalysisStep;

public interface ReportAnalysisStepRepository extends Repository<ReportAnalysisStep, Long> {
	ReportAnalysisStep save(ReportAnalysisStep step);
}
