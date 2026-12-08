package com.bareum.server.domain.analysis.dto.request;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "eventType")
@JsonSubTypes({
	@JsonSubTypes.Type(value = AnalysisProgressEventRequest.class, name = "STEP_PROGRESS"),
	@JsonSubTypes.Type(value = AnalysisFinishedEventRequest.class, name = "ANALYSIS_FINISHED")
})
public sealed interface AnalysisEventRequest permits AnalysisProgressEventRequest, AnalysisFinishedEventRequest {
}
