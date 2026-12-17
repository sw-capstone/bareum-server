package com.bareum.server.domain.member.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

public record WithdrawalCodeRequest(
	@Schema(description = "본인 이메일로 받은 탈퇴 인증번호",
		accessMode = Schema.AccessMode.WRITE_ONLY) @NotBlank @Pattern(regexp = "[0-9]{6}") String code
) {
	@Override
	public String toString() { return "WithdrawalCodeRequest[redacted]"; }
}
