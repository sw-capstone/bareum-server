package com.bareum.server.domain.auth.service;

import org.springframework.stereotype.Service;

import com.bareum.server.domain.auth.dto.request.PasswordResetRequest;
import com.bareum.server.domain.auth.exception.AuthErrorCode;
import com.bareum.server.domain.auth.exception.AuthException;
import com.bareum.server.domain.member.repository.MemberRepository;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class PasswordResetService {
	private final MemberRepository members;
	private final PasswordUpdateService updates;

	public void reset(PasswordResetRequest request) {
		// Use the existing projection so the locked update reads a fresh Member entity.
		var account = members.findLoginAccountByEmailIgnoreCase(request.email())
				.orElseThrow(() -> new AuthException(AuthErrorCode.EMAIL_NOT_REGISTERED));
		updates.update(account.getId(), request.verificationToken(), request.password());
	}
}
