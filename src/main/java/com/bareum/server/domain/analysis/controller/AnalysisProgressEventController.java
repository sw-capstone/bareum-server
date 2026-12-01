package com.bareum.server.domain.analysis.controller;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.bareum.server.domain.analysis.dto.request.AnalysisProgressEventRequest;
import com.bareum.server.domain.analysis.service.command.AnalysisProgressEventService;

import io.swagger.v3.oas.annotations.Hidden;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

@Hidden
@RestController
@RequiredArgsConstructor
public class AnalysisProgressEventController {
	private final AnalysisProgressEventService analysisProgressEventService;

	@PostMapping(path = "/internal/v1/analyses/{analysisId}/events", consumes = MediaType.APPLICATION_JSON_VALUE)
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void receive(@PathVariable long analysisId, @Valid @RequestBody AnalysisProgressEventRequest request) {
		analysisProgressEventService.receive(analysisId, request.eventId(), request.toStepProgress());
	}
}
