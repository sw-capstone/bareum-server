package com.bareum.server.domain.analysis.progress;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;

import com.bareum.server.domain.analysis.entity.ReportAnalysis;
import com.bareum.server.domain.analysis.entity.ValidationCoverage;
import com.bareum.server.domain.analysis.enums.AnalysisAreaCode;
import com.bareum.server.domain.analysis.enums.AnalysisStepCode;
import com.bareum.server.domain.analysis.enums.AnalysisStepStatus;
import com.bareum.server.domain.analysis.exception.AnalysisErrorCode;
import com.bareum.server.domain.analysis.exception.AnalysisException;

import tools.jackson.databind.JsonNode;

public record AnalysisFinishedSnapshot(
	long analysisId,
	Status status,
	Instant finishedAt,
	String failureCode,
	String failureReason,
	List<StepProgress> steps,
	Result result
) {
	public enum Status {
		SUCCEEDED,
		PARTIAL_FAILED,
		FAILED,
		CANCELLED
	}

	public record Result(
		BigDecimal totalScore,
		List<AreaResult> areaResults,
		JsonNode issueGroups,
		ValidationCoverage validationCoverage
	) {
	}

	public record AreaResult(
		AnalysisAreaCode areaCode,
		BigDecimal deductionScore,
		JsonNode resultDetail
	) {
	}

	public void validateFor(long expectedAnalysisId) {
		if (analysisId != expectedAnalysisId || status == null || finishedAt == null || steps == null) {
			throw invalidSnapshot();
		}
		boolean failed = status == Status.PARTIAL_FAILED || status == Status.FAILED;
		if (failed ? failureCode == null || failureCode.isBlank() || failureCode.length() > 30
				|| failureReason == null || failureReason.isBlank() : failureCode != null || failureReason != null) {
			throw invalidSnapshot();
		}
		var remaining = EnumSet.complementOf(EnumSet.of(AnalysisStepCode.REPORT_GENERATION));
		var successful = EnumSet.noneOf(AnalysisStepCode.class);
		for (var step : steps) {
			if (step == null || !remaining.remove(step.stepCode()) || step.finishedAt() == null
					|| step.finishedAt().isAfter(finishedAt)) {
				throw invalidSnapshot();
			}
			if (step.status() == AnalysisStepStatus.SUCCEEDED) {
				successful.add(step.stepCode());
			}
		}
		if (!remaining.isEmpty() || (status == Status.SUCCEEDED && successful.size() != steps.size())) {
			throw invalidSnapshot();
		}
		validateResult(successful);
	}

	private void validateResult(EnumSet<AnalysisStepCode> successful) {
		if (result == null) {
			if (status == Status.SUCCEEDED || status == Status.PARTIAL_FAILED) {
				throw invalidSnapshot();
			}
			return;
		}
		if (result.areaResults() == null || result.issueGroups() == null || !result.issueGroups().isArray()
				|| (result.totalScore() != null && !ReportAnalysis.isStorableScore(result.totalScore()))
				|| (status != Status.CANCELLED
						&& successful.contains(AnalysisStepCode.SCORING) != (result.totalScore() != null))) {
			throw invalidSnapshot();
		}
		var areas = EnumSet.noneOf(AnalysisAreaCode.class);
		for (var area : result.areaResults()) {
			if (area == null || area.areaCode() == null || !areas.add(area.areaCode())
					|| (area.deductionScore() != null && !ReportAnalysis.isStorableScore(area.deductionScore()))) {
				throw invalidSnapshot();
			}
			if (!started(area.areaCode())) {
				throw invalidSnapshot();
			}
		}
		// 시작하지 않은 검사 영역의 이슈는 계약 위반이다. 영역 형식 검사는 카드를 해석할 때 한다.
		for (var group : result.issueGroups()) {
			for (var issue : group.path("issues")) {
				var area = issue.path("areaCode");
				if (area.isString() && Arrays.stream(AnalysisAreaCode.values())
						.anyMatch(code -> code.name().equals(area.asString()) && !started(code))) {
					throw invalidSnapshot();
				}
			}
		}
		if (status == Status.SUCCEEDED && areas.size() != AnalysisAreaCode.values().length) {
			throw invalidSnapshot();
		}
	}

	private boolean started(AnalysisAreaCode area) {
		var code = AnalysisStepCode.valueOf(area.name());
		return steps.stream().noneMatch(step -> step.stepCode() == code && step.startedAt() == null);
	}

	public Instant firstObservedAt() {
		return steps.stream()
				.map(StepProgress::firstObservedAt)
				.min(Instant::compareTo)
				.orElseThrow(AnalysisFinishedSnapshot::invalidSnapshot);
	}

	private static AnalysisException invalidSnapshot() {
		return new AnalysisException(AnalysisErrorCode.INVALID_FINISHED_SNAPSHOT);
	}
}
