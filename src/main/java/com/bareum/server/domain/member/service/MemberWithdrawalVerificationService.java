package com.bareum.server.domain.member.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.bareum.server.domain.auth.dto.request.EmailVerificationConfirmRequest;
import com.bareum.server.domain.auth.dto.request.EmailVerificationRequest;
import com.bareum.server.domain.auth.dto.response.EmailVerificationConfirmResponse;
import com.bareum.server.domain.auth.dto.response.EmailVerificationDeliveryResponse;
import com.bareum.server.domain.auth.enums.VerificationPurpose;
import com.bareum.server.domain.auth.exception.*;
import com.bareum.server.domain.auth.service.*;
import com.bareum.server.domain.member.enums.MemberStatus;
import com.bareum.server.domain.member.enums.SignupMethod;
import com.bareum.server.domain.member.repository.MemberRepository;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class MemberWithdrawalVerificationService {
	private final MemberRepository members;
	private final EmailVerificationRequestLock emailLock;
	private final EmailVerificationSendService sends;
	private final EmailVerificationResendService resends;
	private final EmailVerificationConfirmService confirmations;

	@Transactional
	public EmailVerificationDeliveryResponse send(long memberId) {
		return sends.send(new EmailVerificationRequest(email(memberId), VerificationPurpose.ACCOUNT_WITHDRAWAL));
	}

	@Transactional
	public EmailVerificationDeliveryResponse resend(long memberId) {
		return resends.resend(new EmailVerificationRequest(email(memberId), VerificationPurpose.ACCOUNT_WITHDRAWAL));
	}

	@Transactional(noRollbackFor = EmailVerificationCodeMismatchException.class)
	public EmailVerificationConfirmResponse confirm(long memberId, String code) {
		return confirmations.confirm(new EmailVerificationConfirmRequest(
				email(memberId), VerificationPurpose.ACCOUNT_WITHDRAWAL, code));
	}

	private String email(long memberId) {
		String email = members.findEmailById(memberId)
				.orElseThrow(() -> new AuthException(AuthErrorCode.INVALID_ACCESS_TOKEN));
		emailLock.lockForEmail(email);
		var member = members.findByIdForUpdate(memberId)
				.filter(m -> m.getStatus() == MemberStatus.ACTIVE && m.getWithdrawnAt() == null)
				.orElseThrow(() -> new AuthException(AuthErrorCode.INVALID_ACCESS_TOKEN));
		if (member.getSignupMethod() != SignupMethod.LOCAL || member.getPasswordHash() == null)
			throw new AuthException(AuthErrorCode.GOOGLE_LOGIN_REQUIRED);
		return member.getEmail();
	}
}
