package com.bareum.server.domain.analysis.controller;

import java.util.UUID;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.context.request.async.DeferredResult;

import com.bareum.server.domain.analysis.dto.request.AnalysisStartRequest;
import com.bareum.server.domain.analysis.dto.response.AnalysisReportResponse;
import com.bareum.server.domain.analysis.dto.response.AnalysisResultResponse;
import com.bareum.server.domain.analysis.dto.response.AnalysisStartResponse;
import com.bareum.server.domain.analysis.dto.response.AnalysisStatusResponse;
import com.bareum.server.global.security.LoginPrincipal;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;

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

	@Operation(operationId = "cancelAnalysis",
		summary = "분석 취소",
		description = "ANALYSIS-004. 리포트 생성 중인 경우를 포함하여 대기 또는 진행 중인 분석을 취소하고 해당 실행의 결과를 폐기합니다.")
	@PostMapping("/{analysisId}/cancel")
	@ApiResponse(responseCode = "204", description = "취소 완료 또는 이미 취소된 분석", content = @Content)
	@ApiResponse(responseCode = "400",
		description = "분석 식별자 오류",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/BadRequestProblemDetail")))
	@ApiResponse(responseCode = "401",
		description = "인증 실패",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	@ApiResponse(responseCode = "404",
		description = "분석이 없거나 접근할 수 없음",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	@ApiResponse(responseCode = "409",
		description = "이미 성공 또는 실패로 종료된 분석 (ANALYSIS-0004)",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	ResponseEntity<Void> cancel(
		@Positive @PathVariable long analysisId,
		@Parameter(hidden = true) @AuthenticationPrincipal LoginPrincipal principal
	);

	@Operation(operationId = "retryAnalysis",
		summary = "분석 재시도",
		description = "ANALYSIS-005. 검사 실패 시 전체 검사를 새 분석으로 접수하고, 리포트 생성 실패 시 같은 분석에서 리포트 생성만 재개합니다.")
	@PostMapping(value = "/{analysisId}/retry", produces = MediaType.APPLICATION_JSON_VALUE)
	@ApiResponse(responseCode = "202",
		description = "접수 완료 또는 동일 요청 재전송",
		content = @Content(schema = @Schema(implementation = AnalysisStartResponse.class)))
	@ApiResponse(responseCode = "400",
		description = "분석 식별자 또는 요청 키 오류",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/BadRequestProblemDetail")))
	@ApiResponse(responseCode = "401",
		description = "인증 실패",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	@ApiResponse(responseCode = "404",
		description = "분석이 없거나 접근할 수 없음",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	@ApiResponse(responseCode = "409",
		description = "재시도 불가 상태, 요청 키 충돌, 진행 중인 분석 또는 동일 본문의 성공 분석 존재",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	@ApiResponse(responseCode = "503",
		description = "전체 재검사에 필요한 실행 버전 미설정",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	ResponseEntity<AnalysisStartResponse> retry(
		@Positive @PathVariable long analysisId,
		@Parameter(schema = @Schema(type = "string", format = "uuid")) @Pattern(
			regexp = "[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}") @RequestHeader("Idempotency-Key") String requestKey,
		@Parameter(hidden = true) @AuthenticationPrincipal LoginPrincipal principal
	);

	@Operation(operationId = "getAnalysisStatus",
		summary = "분석 진행 상태 조회",
		description = "ANALYSIS-002. 첫 조회와 버전이 다른 요청은 즉시 응답합니다. 버전이 같으면 변경을 기다립니다.")
	@GetMapping(value = "/{analysisId}/status", produces = MediaType.APPLICATION_JSON_VALUE)
	@ApiResponse(responseCode = "200",
		description = "최신 분석 상태와 7개 단계",
		content = @Content(schema = @Schema(implementation = AnalysisStatusResponse.class)))
	@ApiResponse(responseCode = "204", description = "대기 시간 동안 상태 변경 없음", content = @Content)
	@ApiResponse(responseCode = "400",
		description = "분석 ID 또는 버전 형식 오류",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/BadRequestProblemDetail")))
	@ApiResponse(responseCode = "401",
		description = "인증 실패",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	@ApiResponse(responseCode = "404",
		description = "본인이 조회할 수 있는 분석이 없음",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	@ApiResponse(responseCode = "500",
		description = "분석 단계 누락 (ANALYSIS-0023)",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	DeferredResult<ResponseEntity<AnalysisStatusResponse>> status(
		@Positive @PathVariable long analysisId,
		@PositiveOrZero @RequestParam(required = false) Long afterVersion,
		@Parameter(hidden = true) @AuthenticationPrincipal LoginPrincipal principal
	);

	@Operation(operationId = "getAnalysisResult",
		summary = "분석 결과 집계 조회",
		description = "ANALYSIS-003. 본인 분석의 점수, 영역별 결과, 심각도별 건수, 검증 커버리지와 리포트 생성 상태를 조회합니다.")
	@GetMapping(value = "/{analysisId}/result", produces = MediaType.APPLICATION_JSON_VALUE)
	@ApiResponse(responseCode = "200",
		description = "조회 가능한 분석 결과",
		content = @Content(schema = @Schema(implementation = AnalysisResultResponse.class)))
	@ApiResponse(responseCode = "400",
		description = "분석 ID 형식 오류",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/BadRequestProblemDetail")))
	@ApiResponse(responseCode = "401",
		description = "인증 실패",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	@ApiResponse(responseCode = "404",
		description = "본인이 조회할 수 있는 분석이 없음",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	@ApiResponse(responseCode = "409",
		description = "조회 가능한 결과 없음 (ANALYSIS-0025)",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	@ApiResponse(responseCode = "500",
		description = "분석 단계 누락 (ANALYSIS-0023)",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	AnalysisResultResponse result(
		@Positive @PathVariable long analysisId,
		@Parameter(hidden = true) @AuthenticationPrincipal LoginPrincipal principal
	);

	@Operation(operationId = "getAnalysisReport",
		summary = "결과 리포트 조회",
		description = "ANALYSIS-007. 리포트 생성 단계의 상태를 조회합니다. 성공하면 리포트 본문을, 생성 실패 시 저장된 사유를 반환합니다.")
	@GetMapping(value = "/{analysisId}/result-report", produces = MediaType.APPLICATION_JSON_VALUE)
	@ApiResponse(responseCode = "200",
		description = "생성 대기, 생성 중, 완료 또는 생성 실패",
		content = @Content(schema = @Schema(implementation = AnalysisReportResponse.class)))
	@ApiResponse(responseCode = "400",
		description = "분석 ID 형식 오류",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/BadRequestProblemDetail")))
	@ApiResponse(responseCode = "401",
		description = "인증 실패",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	@ApiResponse(responseCode = "404",
		description = "본인이 조회할 수 있는 분석이 없음",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	@ApiResponse(responseCode = "409",
		description = "리포트 생성 생략 또는 취소 (ANALYSIS-0026), 저장된 카드 상세 또는 원문 조회 불가",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	@ApiResponse(responseCode = "500",
		description = "분석 단계 누락 (ANALYSIS-0023)",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	AnalysisReportResponse report(
		@Positive @PathVariable long analysisId,
		@Parameter(hidden = true) @AuthenticationPrincipal LoginPrincipal principal
	);
}
