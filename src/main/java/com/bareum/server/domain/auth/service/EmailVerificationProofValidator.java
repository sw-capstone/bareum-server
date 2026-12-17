package com.bareum.server.domain.auth.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;

import org.springframework.stereotype.Component;

import com.bareum.server.domain.auth.entity.EmailVerification;
import com.bareum.server.domain.auth.enums.VerificationPurpose;
import com.bareum.server.domain.auth.exception.AuthErrorCode;
import com.bareum.server.domain.auth.exception.AuthException;
import com.bareum.server.domain.auth.repository.EmailVerificationRepository;
import com.bareum.server.domain.member.entity.Member;

import lombok.RequiredArgsConstructor;

/** 이메일 잠금을 획득한 저장 트랜잭션에서 최신 본인 인증 증명을 검증한다. */
@Component
@RequiredArgsConstructor
public class EmailVerificationProofValidator {
	private final EmailVerificationRepository verifications;
	private final EmailVerificationTokenGenerator tokens;
	private final Clock clock;

	public EmailVerification validate(Member member, VerificationPurpose purpose, String token) {
		if (token == null || !token.matches("[A-Za-z0-9_-]{43}"))
			throw new AuthException(AuthErrorCode.EMAIL_VERIFICATION_INVALID);
		var proof = verifications.findFirstByEmailIgnoreCaseAndPurposeOrderByIdDesc(member.getEmail(), purpose)
				.orElseThrow(() -> new AuthException(AuthErrorCode.EMAIL_VERIFICATION_INVALID));
		if (proof.getConsumedAt() != null || proof.getVerifiedAt() == null
				|| proof.getLastSentAt() == null || proof.getVerificationTokenHash() == null
				|| proof.getVerificationExpiresAt() == null
				|| proof.getLastSentAt().isBefore(member.getCreatedAt())
				|| !MessageDigest.isEqual(tokens.hash(token).getBytes(StandardCharsets.UTF_8),
						proof.getVerificationTokenHash().getBytes(StandardCharsets.UTF_8)))
			throw new AuthException(AuthErrorCode.EMAIL_VERIFICATION_INVALID);
		if (!clock.instant().isBefore(proof.getVerificationExpiresAt()))
			throw new AuthException(AuthErrorCode.EMAIL_VERIFICATION_TOKEN_EXPIRED);
		return proof;
	}
}
