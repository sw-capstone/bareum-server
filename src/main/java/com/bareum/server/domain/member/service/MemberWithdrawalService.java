package com.bareum.server.domain.member.service;

import org.springframework.stereotype.Service;

import com.bareum.server.domain.auth.exception.AuthErrorCode;
import com.bareum.server.domain.auth.exception.AuthException;
import com.bareum.server.domain.auth.service.GoogleIdTokenVerifier;
import com.bareum.server.domain.auth.service.GoogleIdTokenVerifier.WithdrawalProof;
import com.bareum.server.domain.member.dto.request.MemberWithdrawalRequest;
import com.bareum.server.domain.member.exception.MemberErrorCode;
import com.bareum.server.domain.member.exception.MemberException;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class MemberWithdrawalService {
	private final GoogleIdTokenVerifier google;
	private final MemberWithdrawalTransaction transaction;

	public void withdraw(long memberId, MemberWithdrawalRequest request) {
		if ((request.verificationToken() == null) == (request.idToken() == null))
			throw new MemberException(MemberErrorCode.WITHDRAWAL_AUTHENTICATION_REQUIRED);
		// 공개 키 조회 등 Google 네트워크 작업은 DB 트랜잭션 밖에서 끝낸다.
		var identity = request.idToken() == null ? null : verifyGoogleProof(request.idToken());
		transaction.withdraw(memberId, request.verificationToken(), identity);
	}

	private WithdrawalProof verifyGoogleProof(String idToken) {
		try {
			return google.verifyForWithdrawal(idToken);
		} catch (AuthException exception) {
			if (exception.getBaseErrorCode() == AuthErrorCode.INVALID_GOOGLE_AUTHENTICATION)
				throw new MemberException(MemberErrorCode.WITHDRAWAL_AUTHENTICATION_REQUIRED);
			throw exception;
		}
	}
}
