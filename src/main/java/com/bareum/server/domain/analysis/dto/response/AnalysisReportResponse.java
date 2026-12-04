package com.bareum.server.domain.analysis.dto.response;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import com.bareum.server.domain.analysis.dto.response.AnalysisResultResponse.AreaSummary;
import com.bareum.server.domain.analysis.dto.response.AnalysisResultResponse.CoverageSummary;
import com.bareum.server.domain.analysis.enums.AnalysisStepStatus;
import com.bareum.server.domain.issue.dto.IssueGroupDetailResponse;

import io.swagger.v3.oas.annotations.media.Schema;

public record AnalysisReportResponse(
	long analysisId,
	AnalysisStepStatus status,
	CompletedReport report,
	GenerationFailure failure
) {
	public record GenerationFailure(
		String code,
		String reason
	) {
	}

	public record CompletedReport(
		long resultReportId,
		@Schema(description = "종합 점수와 이슈 묶음 건수로 만든 임시 요약. AI 파트 요약 확정 후 변경 예정.") String summary,
		BigDecimal totalScore,
		List<AreaSummary> areaResults,
		CoverageSummary validationCoverage,
		List<IssueGroupDetailResponse> issueGroups,
		Instant analyzedAt,
		Instant generatedAt,
		String rulesetVersion,
		String promptVersion
	) {
	}
}
