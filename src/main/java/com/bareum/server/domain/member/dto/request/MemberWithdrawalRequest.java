package com.bareum.server.domain.member.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record MemberWithdrawalRequest(
	@Schema(description = "이메일 계정의 ACCOUNT_WITHDRAWAL 인증 완료 증명. idToken과 둘 중 하나만 전달",
		accessMode = Schema.AccessMode.WRITE_ONLY) @Pattern(regexp = "[A-Za-z0-9_-]{43}") String verificationToken,
	@Schema(description = "현재 회원에 연결된 Google 계정에서 새로 받은 ID Token",
		accessMode = Schema.AccessMode.WRITE_ONLY) @Size(min = 1, max = 8192) String idToken
) {
	@Override
	public String toString() { return "MemberWithdrawalRequest[redacted]"; }
}
