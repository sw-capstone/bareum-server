package com.bareum.server.domain.member.dto.response;

public record GoogleWithdrawalNonceResponse(
	String nonce,
	long expiresIn
) {
	@Override
	public String toString() {
		return "GoogleWithdrawalNonceResponse[redacted]";
	}
}
