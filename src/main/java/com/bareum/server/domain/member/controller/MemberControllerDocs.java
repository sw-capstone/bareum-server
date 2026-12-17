package com.bareum.server.domain.member.controller;

import org.springframework.http.ResponseEntity;

import com.bareum.server.domain.auth.dto.response.EmailVerificationConfirmResponse;
import com.bareum.server.domain.auth.dto.response.EmailVerificationDeliveryResponse;
import com.bareum.server.domain.member.dto.request.MemberNameUpdateRequest;
import com.bareum.server.domain.member.dto.request.MemberWithdrawalRequest;
import com.bareum.server.domain.member.dto.request.WithdrawalCodeRequest;
import com.bareum.server.domain.member.dto.response.GoogleWithdrawalNonceResponse;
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

	@Operation(summary = "회원 탈퇴 인증메일 발송",
		description = "로그인한 이메일·비밀번호 회원의 이메일로만 ACCOUNT_WITHDRAWAL 인증번호를 발송합니다. 본문 없이 요청합니다. Google 전용 계정은 403 AUTH-0015를 반환합니다. 기존 메일 발송 제한과 실패 한도를 적용합니다.",
		security = @SecurityRequirement(name = "bearerAuth"))
	@ApiResponse(responseCode = "202",
		description = "발송 접수. Location의 상태 조회 API에서 SENT·FAILED·CANCELLED를 확인합니다. expiresIn은 초입니다.")
	ResponseEntity<EmailVerificationDeliveryResponse> sendWithdrawalCode(
		@Parameter(hidden = true) LoginPrincipal principal
	);

	@Operation(summary = "회원 탈퇴 인증메일 재발송",
		description = "로그인한 본인 이메일로 재발송합니다. 본문 없이 요청하며, 기존 인증번호와 증명은 교체됩니다.",
		security = @SecurityRequirement(name = "bearerAuth"))
	@ApiResponse(responseCode = "202", description = "발송 접수. 상태 조회 방식과 발송 제한은 최초 발송과 같습니다.")
	ResponseEntity<EmailVerificationDeliveryResponse> resendWithdrawalCode(
		@Parameter(hidden = true) LoginPrincipal principal
	);

	@Operation(summary = "회원 탈퇴 인증번호 확인",
		description = "6자리 인증번호를 확인하고 탈퇴 전용 verificationToken과 expiresIn(초)을 반환합니다. 이 단계에서는 탈퇴하지 않습니다.",
		security = @SecurityRequirement(name = "bearerAuth"))
	@ApiResponse(responseCode = "200", description = "본인 인증 완료. 증명은 최종 탈퇴 요청에서 사용합니다.")
	ResponseEntity<EmailVerificationConfirmResponse> confirmWithdrawalCode(
		@Parameter(hidden = true) LoginPrincipal principal,
		WithdrawalCodeRequest request
	);

	@Operation(summary = "Google 탈퇴 재인증용 nonce 발급",
		description = "본문 없이 요청합니다. Google 인증 요청에 반환된 nonce를 전달합니다. 유효시간은 300초이며 다시 발급하면 이전 값은 만료됩니다.",
		security = @SecurityRequirement(name = "bearerAuth"))
	@ApiResponse(responseCode = "200", description = "nonce와 expiresIn(초)")
	ResponseEntity<GoogleWithdrawalNonceResponse> issueGoogleNonce(@Parameter(hidden = true) LoginPrincipal principal);

	@Operation(summary = "본인 인증 후 회원 탈퇴", description = """
			이메일 계정은 탈퇴 전용 verificationToken, Google 계정은 현재 연결된 계정에서 탈퇴용 nonce로 발급받은 idToken을 전달합니다.
			두 값 중 해당 인증 방식의 값 하나만 전달하며, Google 토큰은 발급 후 5분 이내여야 합니다.
			최종 확인 팝업에서 동의한 뒤 호출합니다. 진행 중인 업로드·파싱·분석·리포트 생성이 있으면 거절합니다.
			성공하면 기존 로그인을 무효화하고 Refresh·CSRF 쿠키를 삭제합니다. credentials: include로 호출합니다.
			계정과 문서 접근은 즉시 종료하고 개인정보·본문·분석 결과를 파기합니다.
			S3 파일과 남은 삭제용 메타데이터는 기존 삭제 재시도를 통해 정리하므로 204는 물리 파일 파기 완료를 뜻하지 않습니다.
			재가입은 즉시 가능하나 새 회원으로 가입하며 이전 기록을 복원하지 않습니다.
			""", security = @SecurityRequirement(name = "bearerAuth"))
	@ApiResponse(responseCode = "204", description = "탈퇴 처리 및 파기 예약 완료", content = @Content)
	@ApiResponse(responseCode = "400", description = "본인 인증 방식·증명 무효(MEMBER-0003, AUTH-0007), 증명 만료(AUTH-0013)")
	@ApiResponse(responseCode = "401",
		description = "로그인 무효(AUTH-0017) 또는 Google 인증 무효·오래된 토큰·nonce 불일치 또는 만료(AUTH-0024)")
	@ApiResponse(responseCode = "409", description = "진행 중인 작업으로 탈퇴 제한(MEMBER-0002). 로그인과 인증 증명을 유지합니다.")
	@ApiResponse(responseCode = "503", description = "Google 검증 설정 누락 또는 일시 장애(AUTH-0025, AUTH-0026)")
	ResponseEntity<Void> withdraw(
		@Parameter(hidden = true) LoginPrincipal principal,
		MemberWithdrawalRequest request
	);
}
