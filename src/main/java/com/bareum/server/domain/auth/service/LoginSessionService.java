package com.bareum.server.domain.auth.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.bareum.server.domain.auth.config.LoginProperties;
import com.bareum.server.domain.auth.exception.AuthErrorCode;
import com.bareum.server.domain.auth.exception.AuthException;
import com.bareum.server.domain.auth.repository.LoginSessionRepository;
import com.bareum.server.domain.member.entity.Member;
import com.bareum.server.domain.member.enums.MemberStatus;
import com.bareum.server.domain.member.enums.SignupMethod;
import com.bareum.server.global.security.LoginPrincipal;

@Service
public class LoginSessionService {
	private static final Duration REMEMBERED_SESSION_TTL = Duration.ofDays(7);

	private final LoginSessionRepository repository;
	private final LoginTokenGenerator tokens;
	private final LoginJwtService jwt;
	private final LoginProperties properties;
	private final Clock clock;

	public LoginSessionService(
		LoginSessionRepository repository,
		LoginTokenGenerator tokens,
		LoginJwtService jwt,
		LoginProperties properties,
		Clock clock
	) {
		this.repository = repository;
		this.tokens = tokens;
		this.jwt = jwt;
		this.properties = properties;
		this.clock = clock;
	}

	@Transactional
	public IssuedLogin issue(EmailLoginCredentialService.ValidatedMember validated) {
		return issue(validated, false);
	}

	@Transactional
	public IssuedLogin issue(EmailLoginCredentialService.ValidatedMember validated, boolean keepSignedIn) {
		var member = repository.findMemberForUpdate(validated.memberId())
				.filter(m -> m.getStatus() == MemberStatus.ACTIVE && m.getWithdrawnAt() == null
						&& m.getSignupMethod() == SignupMethod.LOCAL)
				.orElseThrow(() -> new AuthException(AuthErrorCode.LOGIN_ACCOUNT_RESTRICTED));
		if (!member.getPasswordHash().equals(validated.passwordHash()))
			throw new AuthException(AuthErrorCode.INVALID_LOGIN_CREDENTIALS);
		return issueForLockedMember(member, keepSignedIn);
	}

	// 호출자는 같은 트랜잭션에서 기존 회원 행을 잠그고 상태·인증 수단을 확인하거나 신규 회원 행을 삽입해야 합니다.
	IssuedLogin issueForLockedMember(Member member, boolean keepSignedIn) {
		long memberId = member.getId();
		Instant now = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
		Instant accessExpiry = now.plusSeconds(properties.accessTtlSeconds());
		Instant sessionExpiry = keepSignedIn ? now.plus(REMEMBERED_SESSION_TTL)
				: now.plusSeconds(properties.sessionTtlSeconds());
		UUID family = UUID.randomUUID();
		String refresh = jwt.issue("refresh", memberId, family, now, sessionExpiry, member.getPasswordVersion());
		repository.replaceRefresh(memberId, family, tokens.hash("refresh", refresh), sessionExpiry, keepSignedIn, now);
		String access = jwt.issue("access", memberId, family, now, accessExpiry, member.getPasswordVersion());
		return new IssuedLogin(access, refresh, accessExpiry, sessionExpiry, keepSignedIn);
	}

	@Transactional(readOnly = true)
	public Optional<LoginPrincipal> authenticate(String access) {
		var verified = jwt.verify(access, "access");
		if (verified.isEmpty())
			return Optional.empty();
		var claims = verified.get();
		Instant now = clock.instant();
		return repository.findActivePrincipal(claims.memberId(), claims.family(), claims.passwordVersion(), now);
	}

	@org.springframework.scheduling.annotation.Scheduled(fixedDelay = 3600000, initialDelay = 3600000)
	@Transactional
	public void purgeExpiredSessionRevocations() {
		repository.deleteExpiredRevocations(clock.instant());
	}

	public record IssuedLogin(
		String accessToken,
		String refreshToken,
		Instant accessExpiresAt,
		Instant sessionExpiresAt,
		boolean keepSignedIn
	) {
		@Override
		public String toString() {
			return "IssuedLogin[redacted]";
		}
	}
}
