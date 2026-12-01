package com.bareum.server.domain.analysis.controller;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.bareum.server.domain.analysis.dto.request.AnalysisEventRequest;
import com.bareum.server.domain.analysis.dto.request.AnalysisFinishedEventRequest;
import com.bareum.server.domain.analysis.dto.request.AnalysisProgressEventRequest;
import com.bareum.server.domain.analysis.service.command.AnalysisFinishedEventService;
import com.bareum.server.domain.analysis.service.command.AnalysisProgressEventService;

import io.swagger.v3.oas.annotations.Hidden;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

@Hidden
@RestController
@RequiredArgsConstructor
public class AnalysisProgressEventController {
	private final AnalysisProgressEventService analysisProgressEventService;
	private final AnalysisFinishedEventService analysisFinishedEventService;

	@PostMapping(path = "/internal/v1/analyses/{analysisId}/events", consumes = MediaType.APPLICATION_JSON_VALUE)
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void receive(@PathVariable long analysisId, @Valid @RequestBody AnalysisEventRequest request) {
		switch (request) {
			// 중간 콜백
			case AnalysisProgressEventRequest progress ->
				analysisProgressEventService.receive(analysisId, progress.eventId(), progress.toStepProgress());
			// 종료 콜백
			case AnalysisFinishedEventRequest finished ->
				analysisFinishedEventService.receive(analysisId, finished.eventId(), finished.snapshot());
		}
	}
}
