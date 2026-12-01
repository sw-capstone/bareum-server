package com.bareum.server.domain.analysis.dto.request;

import java.util.UUID;

import com.bareum.server.domain.analysis.progress.AnalysisFinishedSnapshot;

import jakarta.validation.constraints.NotNull;

public record AnalysisFinishedEventRequest(
	@NotNull UUID eventId,
	@NotNull AnalysisFinishedSnapshot snapshot
) implements AnalysisEventRequest {
}
