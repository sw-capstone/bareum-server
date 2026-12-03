package com.bareum.server.domain.analysis.dto.response;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;

import com.bareum.server.domain.analysis.entity.ValidationCoverage;
import com.bareum.server.domain.analysis.enums.AnalysisAreaCode;
import com.bareum.server.domain.analysis.enums.AnalysisStatus;
import com.bareum.server.domain.analysis.enums.AnalysisStepStatus;
import com.bareum.server.domain.issue.enums.IssueSeverity;

public record AnalysisResultResponse(
	long analysisId,
	long reportId,
	AnalysisStatus status,
	String failureCode,
	String failureReason,
	BigDecimal totalScore,
	List<AreaSummary> areaResults,
	Map<IssueSeverity, Integer> severityCounts,
	CoverageSummary validationCoverage,
	ReportGeneration reportGeneration
) {
	public record AreaSummary(
		AnalysisAreaCode areaCode,
		AnalysisStepStatus status,
		BigDecimal deductionScore,
		String failureCode,
		String failureReason
	) {
	}

	public record CoverageSummary(
		int totalChecks,
		int evaluatedChecks,
		int undeterminedChecks,
		BigDecimal coverageRate
	) {
		public static CoverageSummary from(ValidationCoverage coverage) {
			if (coverage == null) {
				return null;
			}
			int total = coverage.totalChecks();
			var rate = total == 0 ? null : BigDecimal.valueOf(coverage.evaluatedChecks())
					.movePointRight(2)
					.divide(BigDecimal.valueOf(total), 2, RoundingMode.HALF_UP);
			return new CoverageSummary(total, coverage.evaluatedChecks(), coverage.undeterminedChecks(), rate);
		}
	}

	public record ReportGeneration(
		AnalysisStepStatus status,
		Long resultReportId,
		String href
	) {
	}
}
