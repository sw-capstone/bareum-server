package com.bareum.server.domain.member.controller;

import org.springframework.http.ResponseEntity;

import com.bareum.server.domain.member.dto.request.MemberNameUpdateRequest;
import com.bareum.server.global.security.LoginPrincipal;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;

@Tag(name = "Member", description = "회원 정보 관리")
public interface MemberControllerDocs {
	@Operation(
		summary = "내 이름 변경",
		description = """
				이메일·Google 가입 회원 모두 Authorization: Bearer 인증으로 본인의 표시 이름을 변경합니다.
				이름은 회원가입과 동일하게 공백만 있는 값을 허용하지 않고 최대 255자이며 입력값을 그대로 저장합니다.
				이메일과 인증 수단은 변경하지 않으며 로그인 세션은 유지합니다.
				성공 시 응답 본문은 없습니다. GET /api/v1/auth/me에서 변경된 이름을 조회할 수 있습니다.
				""",
		security = @SecurityRequirement(name = "bearerAuth"))
	@ApiResponse(responseCode = "204", description = "이름 변경 완료", content = @Content)
	@ApiResponse(responseCode = "400",
		description = "이름 누락·공백·길이 초과 또는 잘못된 요청 본문",
		content = @Content(mediaType = "application/problem+json",
			schema = @Schema(ref = "#/components/schemas/BadRequestProblemDetail")))
	@ApiResponse(responseCode = "401",
		description = "인증 누락·만료·폐기 또는 제한 회원",
		content = @Content(mediaType = "application/problem+json",
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	@ApiResponse(responseCode = "403",
		description = "접근 거부",
		content = @Content(mediaType = "application/problem+json",
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	@ApiResponse(responseCode = "503",
		description = "인증 저장소 일시 장애",
		content = @Content(mediaType = "application/problem+json",
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	@ApiResponse(responseCode = "500",
		description = "회원 정보 저장 실패",
		content = @Content(mediaType = "application/problem+json",
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	ResponseEntity<Void>
			changeName(@Parameter(hidden = true) LoginPrincipal principal, MemberNameUpdateRequest request);
}
