package com.bareum.server.domain.analysis.service.query;

import java.math.BigDecimal;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.bareum.server.domain.analysis.dto.response.AnalysisReportResponse;
import com.bareum.server.domain.analysis.dto.response.AnalysisReportResponse.CompletedReport;
import com.bareum.server.domain.analysis.dto.response.AnalysisReportResponse.GenerationFailure;
import com.bareum.server.domain.analysis.dto.response.AnalysisResultResponse;
import com.bareum.server.domain.analysis.dto.response.AnalysisResultResponse.AreaSummary;
import com.bareum.server.domain.analysis.dto.response.AnalysisResultResponse.CoverageSummary;
import com.bareum.server.domain.analysis.dto.response.AnalysisResultResponse.ReportGeneration;
import com.bareum.server.domain.analysis.dto.response.ResultReportListResponse;
import com.bareum.server.domain.analysis.entity.ReportAnalysisStep;
import com.bareum.server.domain.analysis.enums.AnalysisAreaCode;
import com.bareum.server.domain.analysis.enums.AnalysisStepCode;
import com.bareum.server.domain.analysis.enums.AnalysisStepStatus;
import com.bareum.server.domain.analysis.exception.AnalysisErrorCode;
import com.bareum.server.domain.analysis.exception.AnalysisException;
import com.bareum.server.domain.analysis.repository.AnalysisResultReportRepository;
import com.bareum.server.domain.analysis.repository.ReportAnalysisAreaResultRepository;
import com.bareum.server.domain.analysis.repository.ReportAnalysisRepository;
import com.bareum.server.domain.analysis.repository.ReportAnalysisRepository.OwnedResult;
import com.bareum.server.domain.analysis.repository.ReportAnalysisStepRepository;
import com.bareum.server.domain.issue.enums.IssueSeverity;
import com.bareum.server.domain.issue.service.IssueDetailReader;

import lombok.RequiredArgsConstructor;
import tools.jackson.databind.JsonNode;

@Service
@RequiredArgsConstructor
public class AnalysisResultService {
	private static final int REPORT_PAGE_SIZE = 8;
	private static final List<AnalysisAreaCode> AREA_ORDER = List.of(AnalysisAreaCode.STRUCTURE,
			AnalysisAreaCode.REGULATION, AnalysisAreaCode.EXPRESSION, AnalysisAreaCode.CONSISTENCY);
	private final ReportAnalysisRepository analyses;
	private final ReportAnalysisStepRepository steps;
	private final ReportAnalysisAreaResultRepository areas;
	private final AnalysisResultReportRepository reports;
	private final IssueDetailReader cards;

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public ResultReportListResponse listReports(long memberId, String keyword, int page) {
		String search = keyword == null ? "" : keyword.strip();
		long totalPages = Math.ceilDiv(reports.countVisibleItems(memberId, search), REPORT_PAGE_SIZE);
		if (page > totalPages) {
			return new ResultReportListResponse(List.of(), page, totalPages);
		}
		var items = reports.findVisibleItems(memberId, search, PageRequest.of(page - 1, REPORT_PAGE_SIZE));
		return new ResultReportListResponse(items, page, totalPages);
	}

	// 조회 도중 리포트 생성이 끝나더라도 리포트 ID와 단계 상태를 같은 시점 기준으로 읽는다.
	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public AnalysisResultResponse get(long memberId, long analysisId) {
		// 원본 보고서의 소유자로 접근 권한을 확인한다. 결과 리포트가 생성되기 전에도 분석은 조회할 수 있다.
		var owned = ownedResult(memberId, analysisId);
		var analysis = owned.getAnalysis();
		var status = analysis.getStatus();
		if (!analysis.hasQueryableResult()) {
			throw new AnalysisException(AnalysisErrorCode.ANALYSIS_RESULT_UNAVAILABLE);
		}
		var deductions = deductions(analysisId);
		// 일부 검사가 실패해도 저장된 결과는 보여준다. 이슈 목록이 빈 배열이면 이슈 0건이 확인된 결과다.
		if (analysis.getAiIssueGroups() == null && analysis.getTotalScore() == null && deductions.isEmpty()) {
			throw new AnalysisException(AnalysisErrorCode.ANALYSIS_RESULT_UNAVAILABLE);
		}
		var byStep = activeSteps(analysisId);
		var summaries = areaSummaries(byStep, deductions);
		var generation = byStep.get(AnalysisStepCode.REPORT_GENERATION).getStatus();
		var resultReportId = generation == AnalysisStepStatus.SUCCEEDED ? owned.getResultReportId() : null;
		var report = new ReportGeneration(generation, resultReportId);
		return new AnalysisResultResponse(analysisId, owned.getReportId(), status, analysis.getFailureCode(),
				analysis.getFailureReason(), analysis.getTotalScore(), summaries,
				countSeverities(analysis.getAiIssueGroups(), CompletedAreas.of(status, byStep.values())),
				CoverageSummary.from(analysis.getValidationCoverage()), report);
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public AnalysisReportResponse getReport(long memberId, long analysisId) {
		var analysis = ownedResult(memberId, analysisId).getAnalysis();
		var byStep = activeSteps(analysisId);
		var generation = byStep.get(AnalysisStepCode.REPORT_GENERATION);
		var status = generation.getStatus();
		return switch (status) {
			case PENDING, PROCESSING -> new AnalysisReportResponse(analysisId, status, null, null);
			case FAILED -> new AnalysisReportResponse(analysisId, status, null,
					new GenerationFailure(generation.getFailureCode(), generation.getFailureReason()));
			case SKIPPED, CANCELLED -> throw new AnalysisException(AnalysisErrorCode.REPORT_GENERATION_UNAVAILABLE);
			case SUCCEEDED -> {
				var report = reports.findVisibleByAnalysisId(memberId, analysisId)
						.orElseThrow(() -> new AnalysisException(AnalysisErrorCode.ANALYSIS_NOT_FOUND));
				var body = new CompletedReport(report.getId(), report.getSummary(), analysis.getTotalScore(),
						areaSummaries(byStep, deductions(analysisId)),
						CoverageSummary.from(analysis.getValidationCoverage()),
						cards.readReport(analysis), analysis.getAiFinishedAt(), report.getGeneratedAt(),
						analysis.getRulesetVersion(), analysis.getPromptVersion());
				yield new AnalysisReportResponse(analysisId, status, body, null);
			}
		};
	}

	private OwnedResult ownedResult(long memberId, long analysisId) {
		return analyses.findOwnedResult(memberId, analysisId)
				.orElseThrow(() -> new AnalysisException(AnalysisErrorCode.ANALYSIS_NOT_FOUND));
	}

	private Map<AnalysisStepCode, ReportAnalysisStep> activeSteps(long analysisId) {
		var byStep = new EnumMap<AnalysisStepCode, ReportAnalysisStep>(AnalysisStepCode.class);
		steps.findActiveSteps(analysisId).forEach(step -> byStep.put(step.getStepCode(), step));
		if (byStep.size() != AnalysisStepCode.values().length) {
			throw new AnalysisException(AnalysisErrorCode.ANALYSIS_STEPS_INCOMPLETE);
		}
		return byStep;
	}

	private Map<AnalysisAreaCode, BigDecimal> deductions(long analysisId) {
		var deductions = new EnumMap<AnalysisAreaCode, BigDecimal>(AnalysisAreaCode.class);
		for (var row : areas.findDeductions(analysisId)) {
			deductions.put(row.getAreaCode(), row.getDeductionScore());
		}
		return deductions;
	}

	private List<AreaSummary> areaSummaries(
		Map<AnalysisStepCode, ReportAnalysisStep> byStep,
		Map<AnalysisAreaCode, BigDecimal> deductions
	) {
		// 미수행 영역에는 감점 기록이 없어도 단계 상태는 남는다. 네 검사 영역을 모두 응답에 포함한다.
		return AREA_ORDER.stream().map(code -> {
			var step = byStep.get(AnalysisStepCode.valueOf(code.name()));
			return new AreaSummary(code, step.getStatus(), deductions.get(code), step.getFailureCode(),
					step.getFailureReason());
		}).toList();
	}

	// 카드 안의 개별 이슈를 센다. 목록이 비면 등급별 0건, 하나라도 심각도를 판별할 수 없으면 집계 전체를 null로 반환한다.
	// 일부 영역만 완료됐는데 이슈의 검사 영역을 알 수 없으면 걸러낼 수 없으므로 null로 반환한다.
	private static Map<IssueSeverity, Integer> countSeverities(JsonNode groups, Set<AnalysisAreaCode> completed) {
		if (groups == null || !groups.isArray()) {
			return null;
		}
		boolean allCompleted = completed.size() == AnalysisAreaCode.values().length;
		var counts = new EnumMap<IssueSeverity, Integer>(IssueSeverity.class);
		for (var severity : IssueSeverity.values()) {
			counts.put(severity, 0);
		}
		for (var group : groups) {
			var issues = group.path("issues");
			if (!issues.isArray()) {
				return null;
			}
			for (var issue : issues) {
				try {
					var severity = IssueSeverity.valueOf(issue.path("severity").asString(""));
					if (allCompleted
							|| completed.contains(AnalysisAreaCode.valueOf(issue.path("areaCode").asString("")))) {
						counts.merge(severity, 1, Integer::sum);
					}
				} catch (IllegalArgumentException unknownValue) {
					return null;
				}
			}
		}
		return counts;
	}
}
