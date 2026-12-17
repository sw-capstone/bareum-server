package com.bareum.server.domain.auth.service;

import java.time.Clock;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import com.bareum.server.domain.auth.enums.VerificationPurpose;
import com.bareum.server.domain.auth.exception.AuthErrorCode;
import com.bareum.server.domain.auth.exception.AuthException;
import com.bareum.server.domain.auth.repository.LoginSessionRepository;
import com.bareum.server.domain.member.enums.MemberStatus;
import com.bareum.server.domain.member.enums.SignupMethod;
import com.bareum.server.domain.member.repository.MemberRepository;

import lombok.RequiredArgsConstructor;

/** 로그인 화면과 계정 설정의 비밀번호 저장에 공통으로 사용하는 트랜잭션. */
@Service
@RequiredArgsConstructor
public class PasswordUpdateService {
	private final MemberRepository members;
	private final EmailVerificationRequestLock emailLock;
	private final EmailVerificationProofValidator proofs;
	private final EmailSignupPasswordPolicy passwordPolicy;
	private final PasswordHashService passwords;
	private final LoginSessionRepository sessions;
	private final Clock clock;

	@Transactional
	public void update(long memberId, String verificationToken, String newPassword) {
		String email = members.findEmailById(memberId)
				.orElseThrow(() -> new AuthException(AuthErrorCode.INVALID_ACCESS_TOKEN));
		emailLock.lockForEmail(email);
		var member = members.findByIdForUpdate(memberId)
				.orElseThrow(() -> new AuthException(AuthErrorCode.INVALID_ACCESS_TOKEN));
		if (member.getStatus() != MemberStatus.ACTIVE || member.getWithdrawnAt() != null)
			throw new AuthException(AuthErrorCode.LOGIN_ACCOUNT_RESTRICTED);
		if (member.getSignupMethod() != SignupMethod.LOCAL || !StringUtils.hasText(member.getPasswordHash()))
			throw new AuthException(AuthErrorCode.PASSWORD_RESET_NOT_ALLOWED);
		var proof = proofs.validate(member, VerificationPurpose.PASSWORD_RESET, verificationToken);
		if (!passwordPolicy.isValid(newPassword))
			throw new AuthException(AuthErrorCode.INVALID_SIGNUP_PASSWORD);
		if (passwords.matches(newPassword, member.getPasswordHash()))
			throw new AuthException(AuthErrorCode.PASSWORD_UNCHANGED);

		String hash = passwords.hash(newPassword);
		var now = clock.instant();
		proof.consume(now);
		member.changePassword(hash);
		sessions.findRefreshForUpdate(memberId).ifPresent(session -> sessions.revokeRefresh(session, now));
	}
}
