package com.bareum.server.domain.auth.dto.response;

import com.bareum.server.domain.member.entity.Member;

import io.swagger.v3.oas.annotations.media.Schema;

public record CurrentUserResponse(
	Long memberId,
	String name,
	String email,
	@Schema(description = "바름 이메일 로그인 비밀번호 보유 여부. false이면 비밀번호 변경 입력을 제한합니다.") boolean hasPassword
) {
	public static CurrentUserResponse from(Member member) {
		return new CurrentUserResponse(member.getId(), member.getName(), member.getEmail(),
				member.getPasswordHash() != null && !member.getPasswordHash().isBlank());
	}

	@Override
	public String toString() {
		return "CurrentUserResponse[redacted]";
	}
}
