package com.bareum.server.domain.member.service;

import java.time.Clock;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.bareum.server.domain.auth.enums.VerificationPurpose;
import com.bareum.server.domain.auth.exception.AuthErrorCode;
import com.bareum.server.domain.auth.exception.AuthException;
import com.bareum.server.domain.auth.repository.GoogleIdentityRepository;
import com.bareum.server.domain.auth.service.EmailVerificationProofValidator;
import com.bareum.server.domain.auth.service.EmailVerificationRequestLock;
import com.bareum.server.domain.auth.service.EmailVerificationTokenGenerator;
import com.bareum.server.domain.auth.service.GoogleIdTokenVerifier.WithdrawalProof;
import com.bareum.server.domain.member.entity.MemberErasure;
import com.bareum.server.domain.member.enums.*;
import com.bareum.server.domain.member.exception.*;
import com.bareum.server.domain.member.repository.*;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class MemberWithdrawalTransaction {
	private final MemberRepository members;
	private final MemberAuthRepository connections;
	private final GoogleIdentityRepository google;
	private final EmailVerificationRequestLock emailLock;
	private final EmailVerificationProofValidator proofs;
	private final EmailVerificationTokenGenerator tokens;
	private final MemberWithdrawalDataRepository data;
	private final MemberErasureRepository erasures;
	private final Clock clock;

	@Transactional
	public void withdraw(long memberId, String token, WithdrawalProof identity) {
		// Google 가입과 동일하게 sub → email → member 순서로 잠근다.
		String subject = connections.findGoogleSubject(memberId).orElse(null);
		if (subject != null)
			google.lockSubject(subject);
		String email = members.findEmailById(memberId)
				.orElseThrow(() -> new AuthException(AuthErrorCode.INVALID_ACCESS_TOKEN));
		emailLock.lockForEmail(email);
		var member = members.findByIdForUpdate(memberId)
				.filter(m -> m.getStatus() == MemberStatus.ACTIVE && m.getWithdrawnAt() == null)
				.orElseThrow(() -> new AuthException(AuthErrorCode.INVALID_ACCESS_TOKEN));
		var now = clock.instant();
		if (member.getSignupMethod() == SignupMethod.LOCAL) {
			if (identity != null)
				throw new MemberException(MemberErrorCode.WITHDRAWAL_AUTHENTICATION_REQUIRED);
			proofs.validate(member, VerificationPurpose.ACCOUNT_WITHDRAWAL, token).consume(now);
		} else if (identity == null || !identity.subject().equals(subject)
				|| !connections.existsByMember_IdAndProviderAndProviderUserIdAndUnlinkedAtIsNull(
						memberId, OAuthProvider.GOOGLE, subject)) {
			throw new MemberException(MemberErrorCode.WITHDRAWAL_AUTHENTICATION_REQUIRED);
		} else if (!google.consumeWithdrawalNonce(memberId, tokens.hash(identity.nonce()), now)) {
			throw new MemberException(MemberErrorCode.WITHDRAWAL_AUTHENTICATION_REQUIRED);
		}
		data.lockDocuments(memberId);
		if (data.hasUnfinishedWork(memberId))
			throw new MemberException(MemberErrorCode.WITHDRAWAL_IN_PROGRESS_WORK);
		data.eraseAuthentication(memberId, email, subject);
		data.scheduleFiles(memberId, now);
		data.eraseDocumentContent(memberId);
		member.withdraw(now);
		erasures.save(MemberErasure.request(memberId, now));
	}
}
