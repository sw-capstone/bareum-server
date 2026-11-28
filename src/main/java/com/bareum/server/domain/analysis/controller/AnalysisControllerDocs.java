package com.bareum.server.domain.analysis.controller;

import java.util.UUID;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;

import com.bareum.server.domain.analysis.dto.request.AnalysisStartRequest;
import com.bareum.server.domain.analysis.dto.response.AnalysisStartResponse;
import com.bareum.server.global.security.LoginPrincipal;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;

@Tag(name = "Analysis", description = "보고서 분석")
@SecurityRequirement(name = "bearerAuth")
@RequestMapping("/api/v1/analyses")
public interface AnalysisControllerDocs {
	@Operation(operationId = "startAnalysis",
		summary = "분석 시작",
		description = "ANALYSIS-001. 접수한 보고서의 분석과 7개 단계를 등록합니다. "
				+ "같은 보고서와 요청 키로 재전송하면 기존 분석 식별자를 반환합니다.")
	@PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
	@ApiResponse(responseCode = "202",
		description = "접수 완료 또는 동일 요청 재전송",
		content = @Content(schema = @Schema(implementation = AnalysisStartResponse.class)))
	@ApiResponse(responseCode = "400",
		description = "보고서 식별자 또는 요청 키 오류",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/BadRequestProblemDetail")))
	@ApiResponse(responseCode = "401",
		description = "인증 실패",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	@ApiResponse(responseCode = "404",
		description = "보고서가 없거나 접근할 수 없음",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	@ApiResponse(responseCode = "409",
		description = "요청 키 충돌, 접수 미완료 또는 취소, 진행 중인 분석 또는 동일 본문의 성공 분석 존재",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	@ApiResponse(responseCode = "503",
		description = "분석 실행 버전 설정 미완료",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	ResponseEntity<AnalysisStartResponse> start(
		@Valid @RequestBody AnalysisStartRequest request,
		@RequestHeader("Idempotency-Key") UUID requestKey,
		@Parameter(hidden = true) @AuthenticationPrincipal LoginPrincipal principal
	);
}
