package com.bareum.server.domain.auth.service;

import org.springframework.stereotype.Service;

import com.bareum.server.domain.auth.dto.request.EmailVerificationConfirmRequest;
import com.bareum.server.domain.auth.dto.request.EmailVerificationRequest;
import com.bareum.server.domain.auth.dto.request.PasswordChangeRequest;
import com.bareum.server.domain.auth.dto.response.EmailVerificationConfirmResponse;
import com.bareum.server.domain.auth.dto.response.EmailVerificationDeliveryResponse;
import com.bareum.server.domain.auth.enums.VerificationPurpose;
import com.bareum.server.domain.auth.exception.AuthErrorCode;
import com.bareum.server.domain.auth.exception.AuthException;
import com.bareum.server.domain.member.repository.MemberRepository;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class AccountPasswordService {
	private final MemberRepository members;
	private final EmailVerificationSendService sends;
	private final EmailVerificationResendService resends;
	private final EmailVerificationConfirmService confirmations;
	private final EmailVerificationAccountValidator accounts;
	private final PasswordUpdateService updates;

	public EmailVerificationDeliveryResponse send(long memberId) {
		return sends.send(new EmailVerificationRequest(email(memberId), VerificationPurpose.PASSWORD_RESET));
	}

	public EmailVerificationDeliveryResponse resend(long memberId) {
		return resends.resend(new EmailVerificationRequest(email(memberId), VerificationPurpose.PASSWORD_RESET));
	}

	public EmailVerificationConfirmResponse confirm(long memberId, String code) {
		String email = email(memberId);
		accounts.checkCanSend(email, VerificationPurpose.PASSWORD_RESET);
		return confirmations
				.confirm(new EmailVerificationConfirmRequest(email, VerificationPurpose.PASSWORD_RESET, code));
	}

	public void change(long memberId, PasswordChangeRequest request) {
		// Let the common transaction load the member only after taking the email lock.
		updates.update(memberId, request.verificationToken(), request.password());
	}

	private String email(long memberId) {
		return members.findEmailById(memberId).orElseThrow(() -> new AuthException(AuthErrorCode.INVALID_ACCESS_TOKEN));
	}
}
