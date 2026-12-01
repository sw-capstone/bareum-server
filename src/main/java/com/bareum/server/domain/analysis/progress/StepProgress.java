package com.bareum.server.domain.analysis.progress;

import java.time.Instant;

import com.bareum.server.domain.analysis.enums.AnalysisStepCode;
import com.bareum.server.domain.analysis.enums.AnalysisStepStatus;
import com.bareum.server.domain.analysis.exception.AnalysisErrorCode;
import com.bareum.server.domain.analysis.exception.AnalysisException;

public record StepProgress(
	AnalysisStepCode stepCode,
	AnalysisStepStatus status,
	Instant startedAt,
	Instant finishedAt,
	String failureCode,
	String failureReason
) {
	public StepProgress {
		if (stepCode == null || stepCode == AnalysisStepCode.REPORT_GENERATION || status == null) {
			throw new AnalysisException(AnalysisErrorCode.INVALID_PROGRESS_EVENT);
		}
		boolean validTimes = switch (status) {
			case PROCESSING -> startedAt != null && finishedAt == null;
			case SUCCEEDED, FAILED -> startedAt != null && finishedAt != null;
			case SKIPPED -> startedAt == null && finishedAt != null;
			case CANCELLED -> finishedAt != null;
			case PENDING -> false;
		};
		boolean validFailure = status == AnalysisStepStatus.FAILED
				? failureCode != null && !failureCode.isBlank() && failureCode.length() <= 30
						&& failureReason != null && !failureReason.isBlank()
				: failureCode == null && failureReason == null;
		if (!validTimes || !validFailure
				|| (startedAt != null && finishedAt != null && finishedAt.isBefore(startedAt))) {
			throw new AnalysisException(AnalysisErrorCode.INVALID_PROGRESS_EVENT);
		}
	}

	public Instant firstObservedAt() {
		return startedAt != null ? startedAt : finishedAt;
	}
}
