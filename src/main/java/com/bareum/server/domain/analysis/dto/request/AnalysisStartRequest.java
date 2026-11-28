package com.bareum.server.domain.analysis.dto.request;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

public record AnalysisStartRequest(
	@NotNull @Positive Long reportId
) {
}
