package com.bareum.server.domain.analysis.dto.request;

import java.time.Instant;
import java.util.UUID;

import com.bareum.server.domain.analysis.enums.AnalysisStepCode;
import com.bareum.server.domain.analysis.enums.AnalysisStepStatus;
import com.bareum.server.domain.analysis.progress.StepProgress;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record AnalysisProgressEventRequest(
	@NotNull UUID eventId,
	@NotNull AnalysisStepCode stepCode,
	@NotNull AnalysisStepStatus status,
	Instant startedAt,
	Instant finishedAt,
	@Size(max = 30) String failureCode,
	String failureReason
) implements AnalysisEventRequest {
	public StepProgress toStepProgress() {
		return new StepProgress(stepCode, status, startedAt, finishedAt, failureCode, failureReason);
	}
}
