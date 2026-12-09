package com.bareum.server.domain.analysis.controller;

import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

import com.bareum.server.domain.analysis.dto.response.ResultReportListResponse;
import com.bareum.server.global.security.LoginPrincipal;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Positive;

@Tag(name = "Analysis")
@SecurityRequirement(name = "bearerAuth")
public interface ResultReportControllerDocs {
	@Operation(operationId = "listResultReports",
		summary = "결과 리포트 목록 조회",
		description = "ANALYSIS-008. 본인의 삭제되지 않은 완료 리포트를 파일명으로 검색하고, 생성 시각과 결과 리포트 ID 내림차순으로 페이지당 최대 8건을 반환합니다.")
	@GetMapping(value = "/api/v1/result-reports", produces = MediaType.APPLICATION_JSON_VALUE)
	@ApiResponse(responseCode = "200",
		description = "조회 성공. 요청한 페이지에 항목이 없으면 빈 목록과 실제 전체 페이지 수를 반환합니다.",
		content = @Content(schema = @Schema(implementation = ResultReportListResponse.class)))
	@ApiResponse(responseCode = "400",
		description = "페이지 번호가 양의 정수가 아닙니다.",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/BadRequestProblemDetail")))
	@ApiResponse(responseCode = "401",
		description = "인증 실패",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	ResultReportListResponse list(
		@Parameter(
			description = "확정 파일명 부분 검색. 앞뒤 공백을 제거하고 영문 대소문자를 구분하지 않습니다. %와 _는 일반 문자이며 빈 검색어는 전체 조회입니다.") @RequestParam(
				required = false) String keyword,
		@Parameter(description = "1부터 시작하는 페이지 번호. 생략하면 첫 페이지를 조회합니다.",
			schema = @Schema(minimum = "1", defaultValue = "1")) @Positive @RequestParam(defaultValue = "1") int page,
		@Parameter(hidden = true) @AuthenticationPrincipal LoginPrincipal principal
	);
}
