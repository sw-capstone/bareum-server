package com.bareum.server.domain.member.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record MemberNameUpdateRequest(
	@Schema(description = "프로필 표시 이름",
		example = "사용자") @NotBlank @Size(max = 255) @Pattern(regexp = "[^\\x00]*") String name
) {
	@Override
	public String toString() {
		return "MemberNameUpdateRequest[redacted]";
	}
}
