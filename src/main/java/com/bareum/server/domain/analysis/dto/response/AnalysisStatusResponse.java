package com.bareum.server.domain.analysis.dto.response;

import java.util.Comparator;
import java.util.List;

import com.bareum.server.domain.analysis.enums.AnalysisStatus;
import com.bareum.server.domain.analysis.enums.AnalysisStepCode;
import com.bareum.server.domain.analysis.enums.AnalysisStepStatus;
import com.bareum.server.domain.analysis.exception.AnalysisErrorCode;
import com.bareum.server.domain.analysis.exception.AnalysisException;
import com.bareum.server.domain.analysis.repository.ReportAnalysisStepRepository.StatusRow;

public record AnalysisStatusResponse(
	long analysisId,
	AnalysisStatus status,
	long version,
	int progress,
	String failureCode,
	String failureReason,
	boolean canRetryAnalysis,
	List<Step> steps
) {
	public record Step(
		AnalysisStepCode stepCode,
		AnalysisStepStatus status,
		String failureCode,
		String failureReason
	) {
	}

	public static AnalysisStatusResponse from(long analysisId, List<StatusRow> rows) {
		if (rows.size() != AnalysisStepCode.values().length) {
			throw new AnalysisException(AnalysisErrorCode.ANALYSIS_STEPS_INCOMPLETE);
		}
		var analysis = rows.getFirst();
		var steps = rows.stream()
				.sorted(Comparator.comparing(StatusRow::getStepCode))
				.map(row -> new Step(row.getStepCode(), row.getStepStatus(), row.getStepFailureCode(),
						row.getStepFailureReason()))
				.toList();
		long succeeded = steps.stream().filter(step -> step.status() == AnalysisStepStatus.SUCCEEDED).count();
		var status = analysis.getAnalysisStatus();
		return new AnalysisStatusResponse(analysisId, status, analysis.getVersion(),
				(int)Math.round(succeeded * 100.0 / steps.size()), analysis.getAnalysisFailureCode(),
				analysis.getAnalysisFailureReason(),
				status == AnalysisStatus.PARTIAL_FAILED || status == AnalysisStatus.FAILED, steps);
	}
}
