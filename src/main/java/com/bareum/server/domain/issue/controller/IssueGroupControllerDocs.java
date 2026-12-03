package com.bareum.server.domain.issue.controller;

import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;

import com.bareum.server.domain.issue.dto.IssueGroupDetailResponse;
import com.bareum.server.domain.issue.dto.IssueGroupListResponse;
import com.bareum.server.global.security.LoginPrincipal;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Positive;

@Tag(name = "Issue", description = "분석 이슈 카드")
@SecurityRequirement(name = "bearerAuth")
@RequestMapping("/api/v1")
public interface IssueGroupControllerDocs {
	@Operation(operationId = "getIssueGroupDetail",
		summary = "이슈 카드 상세 조회",
		description = "ISSUE-001. 분석 당시 원문과 위치, 개별 이슈의 판정 사유와 근거, 카드 수정안을 조회합니다.")
	@GetMapping(value = "/issue-groups/{groupId}", produces = MediaType.APPLICATION_JSON_VALUE)
	@ApiResponse(responseCode = "200",
		description = "이슈 카드 상세",
		content = @Content(schema = @Schema(implementation = IssueGroupDetailResponse.class)))
	@ApiResponse(responseCode = "400",
		description = "카드 ID 형식 오류",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/BadRequestProblemDetail")))
	@ApiResponse(responseCode = "401",
		description = "인증 실패",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	@ApiResponse(responseCode = "404",
		description = "본인이 조회할 수 있는 카드가 없음",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	@ApiResponse(responseCode = "409",
		description = "상세 결과 또는 연결된 원문을 조회할 수 없음",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	IssueGroupDetailResponse getDetail(
		@Positive @PathVariable long groupId,
		@Parameter(hidden = true) @AuthenticationPrincipal LoginPrincipal principal
	);

	@Operation(operationId = "listAnalysisIssueGroups",
		summary = "이슈 카드 목록 조회",
		description = "ISSUE-007. 본인 분석의 이슈 카드 목록과 표시 PDF의 위치를 문서 순서로 조회합니다.")
	@GetMapping(value = "/analyses/{analysisId}/issue-groups", produces = MediaType.APPLICATION_JSON_VALUE)
	@ApiResponse(responseCode = "200",
		description = "이슈 카드 목록",
		content = @Content(schema = @Schema(implementation = IssueGroupListResponse.class)))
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
		description = "조회 가능한 결과 없음 또는 카드 형식 미지원",
		content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	IssueGroupListResponse issueGroups(
		@Positive @PathVariable long analysisId,
		@Parameter(hidden = true) @AuthenticationPrincipal LoginPrincipal principal
	);
}
