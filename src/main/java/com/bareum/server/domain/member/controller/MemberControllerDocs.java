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
				이름은 공백만 있는 값과 NUL 문자(U+0000)를 허용하지 않으며 최대 255자입니다. 검증된 입력값을 그대로 저장합니다.
				이메일과 인증 수단은 변경하지 않으며 로그인 세션은 유지합니다.
				성공 시 응답 본문은 없습니다. GET /api/v1/auth/me에서 변경된 이름을 조회할 수 있습니다.
				Bearer 토큰을 사용하는 요청은 기존 정책에 따라 CSRF 검사에서 제외합니다.
				Bearer와 CSRF 토큰을 모두 생략하면 CSRF 검사에서 먼저 차단되어 403 AUTH-0018을 반환합니다.
				유효한 CSRF 쿠키·헤더를 보내도 Bearer 인증이 없으면 401 AUTH-0017을 반환합니다.
				""",
		security = @SecurityRequirement(name = "bearerAuth"))
	@ApiResponse(responseCode = "204", description = "이름 변경 완료", content = @Content)
	@ApiResponse(responseCode = "400",
		description = "이름 누락·공백·NUL 문자·길이 초과 또는 잘못된 요청 본문",
		content = @Content(mediaType = "application/problem+json",
			schema = @Schema(ref = "#/components/schemas/BadRequestProblemDetail")))
	@ApiResponse(responseCode = "401",
		description = "Bearer 토큰 무효·만료·폐기·제한 회원 또는 CSRF 검증 통과 후 인증 누락 (AUTH-0017)",
		content = @Content(mediaType = "application/problem+json",
			schema = @Schema(ref = "#/components/schemas/ProblemDetail")))
	@ApiResponse(responseCode = "403",
		description = "Bearer 인증 미사용 요청의 CSRF 검증 실패(두 토큰 모두 누락 포함) 또는 접근 거부 (AUTH-0018)",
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
