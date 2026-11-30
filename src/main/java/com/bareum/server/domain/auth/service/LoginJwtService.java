package com.bareum.server.domain.auth.service;

import java.text.ParseException;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.bareum.server.domain.auth.config.LoginJwtProperties;
import com.bareum.server.domain.auth.exception.AuthErrorCode;
import com.bareum.server.domain.auth.exception.AuthException;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

@Component
public class LoginJwtService {
	private static final String ISSUER = "bareum-server";
	private static final String AUDIENCE = "bareum-web";
	private final LoginJwtProperties properties;
	private final Clock clock;

	public LoginJwtService(LoginJwtProperties properties, Clock clock) {
		this.properties = properties;
		this.clock = clock;
	}

	public String issue(
		String purpose,
		long memberId,
		UUID family,
		Instant issuedAt,
		Instant expiresAt,
		long passwordVersion
	) {
		if (!List.of("access", "refresh").contains(purpose) || memberId < 1
				|| !expiresAt.isAfter(issuedAt) || passwordVersion < 0)
			throw new IllegalArgumentException("Invalid token claims");
		var claims = new JWTClaimsSet.Builder().issuer(ISSUER)
				.audience(AUDIENCE)
				.subject(Long.toString(memberId))
				.jwtID(UUID.randomUUID().toString())
				.issueTime(Date.from(issuedAt))
				.expirationTime(Date.from(expiresAt))
				.claim("token_use", purpose)
				.claim("family", family.toString())
				.claim("password_version", passwordVersion)
				.build();
		var signed = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256)
				.type(JOSEObjectType.JWT)
				.build(), claims);
		try {
			signed.sign(new MACSigner(key()));
			return signed.serialize();
		} catch (JOSEException failure) {
			throw unavailable();
		}
	}

	public Optional<VerifiedToken> verify(String value, String purpose) {
		return verify(value, purpose, false);
	}

	// Expired refresh tokens may identify the session to end; they cannot authenticate or renew.
	Optional<VerifiedToken> verifyForLogout(String value) {
		return verify(value, "refresh", true);
	}

	private Optional<VerifiedToken> verify(String value, String purpose, boolean allowExpired) {
		if (value == null || value.length() > 8192
				|| !value.matches("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+"))
			return Optional.empty();
		byte[] key = key();
		try {
			SignedJWT token = SignedJWT.parse(value);
			if (!JWSAlgorithm.HS256.equals(token.getHeader().getAlgorithm())
					|| !JOSEObjectType.JWT.equals(token.getHeader().getType())
					|| token.getHeader().getCriticalParams() != null
					|| !token.verify(new MACVerifier(key)))
				return Optional.empty();
			JWTClaimsSet claims = token.getJWTClaimsSet();
			Instant now = clock.instant();
			if (!ISSUER.equals(claims.getIssuer()) || !List.of(AUDIENCE).equals(claims.getAudience())
					|| !purpose.equals(claims.getStringClaim("token_use"))
					|| claims.getIssueTime() == null || claims.getIssueTime().toInstant().isAfter(now)
					|| claims.getExpirationTime() == null
					|| (!allowExpired && !claims.getExpirationTime().toInstant().isAfter(now))
					|| !claims.getExpirationTime().after(claims.getIssueTime())
					|| (claims.getNotBeforeTime() != null && claims.getNotBeforeTime().toInstant().isAfter(now)))
				return Optional.empty();
			long memberId = Long.parseLong(claims.getSubject());
			UUID family = UUID.fromString(claims.getStringClaim("family"));
			UUID.fromString(claims.getJWTID());
			Object versionClaim = claims.getClaim("password_version");
			if (claims.getClaims().containsKey("password_version")
					&& !(versionClaim instanceof Long || versionClaim instanceof Integer))
				return Optional.empty();
			// Tokens issued before the migration belong only to unchanged passwords (version 0).
			long passwordVersion = versionClaim == null ? 0 : ((Number)versionClaim).longValue();
			if (memberId < 1 || passwordVersion < 0)
				return Optional.empty();
			return Optional
					.of(new VerifiedToken(memberId, family, claims.getExpirationTime().toInstant(), passwordVersion));
		} catch (ParseException | JOSEException | IllegalArgumentException | NullPointerException invalid) {
			return Optional.empty();
		}
	}

	private byte[] key() {
		try {
			byte[] key = Base64.getDecoder().decode(properties.signingKey());
			if (key.length < 32)
				throw unavailable();
			return key;
		} catch (IllegalArgumentException | NullPointerException invalid) {
			throw unavailable();
		}
	}

	private AuthException unavailable() { return new AuthException(AuthErrorCode.LOGIN_SERVICE_UNAVAILABLE); }

	public record VerifiedToken(
		long memberId,
		UUID family,
		Instant expiresAt,
		long passwordVersion
	) {
	}
}
