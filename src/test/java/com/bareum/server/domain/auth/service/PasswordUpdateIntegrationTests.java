package com.bareum.server.domain.auth.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.bareum.server.domain.auth.dto.request.EmailLoginRequest;
import com.bareum.server.domain.auth.entity.EmailVerification;
import com.bareum.server.domain.auth.enums.VerificationPurpose;
import com.bareum.server.domain.auth.exception.AuthErrorCode;
import com.bareum.server.domain.auth.exception.AuthException;
import com.bareum.server.domain.auth.repository.EmailVerificationRepository;
import com.bareum.server.domain.member.entity.Member;
import com.bareum.server.domain.member.repository.MemberRepository;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

@SpringBootTest(properties = "auth.email-verification.outbox.enabled=false")
class PasswordUpdateIntegrationTests {
	private static final Instant NOW = Instant.parse("2026-11-30T00:00:00Z");
	private static final String OLD_PASSWORD = String.join("", "Previous", "Password", "123!");
	private static final String NEW_PASSWORD = String.join("", "Updated", "Password", "456!");
	private static String storedHash;
	private final List<Long> memberIds = new ArrayList<>();
	private final List<Long> proofIds = new ArrayList<>();
	@Autowired
	private MemberRepository members;
	@Autowired
	private EmailVerificationRepository verifications;
	@Autowired
	private EmailVerificationTokenGenerator tokens;
	@Autowired
	private PasswordHashService passwords;
	@Autowired
	private PasswordUpdateService updates;
	@Autowired
	private EmailLoginService login;
	@Autowired
	private EmailLoginCredentialService credentials;
	@Autowired
	private LoginSessionService sessions;
	@Autowired
	private TokenRenewService renewals;
	@Autowired
	private LogoutService logout;
	@Autowired
	private LoginTokenGenerator loginTokens;
	@Autowired
	private LoginJwtService jwt;
	@Autowired
	private JdbcTemplate jdbc;
	@Autowired
	private PlatformTransactionManager transactions;
	@MockitoBean
	private Clock clock;
	private Member member;
	private String token;
	private EmailVerification proof;

	@BeforeEach
	void setUp() {
		when(clock.instant()).thenReturn(NOW);
		if (storedHash == null)
			storedHash = passwords.hash(OLD_PASSWORD);
		member = member(false);
		token = tokens.generate();
		proof = proof(member, VerificationPurpose.PASSWORD_RESET, token);
	}

	@AfterEach
	void cleanUp() {
		for (long id : proofIds)
			verifications.deleteById(id);
		for (long id : memberIds) {
			String email = members.findEmailById(id).orElseThrow();
			jdbc.update("DELETE FROM login_request_window WHERE email_key=?",
					loginTokens.hash("login-limit", jdbc.queryForObject("SELECT upper(?)", String.class, email)));
			jdbc.update("DELETE FROM refresh_token WHERE member_id=?", id);
			jdbc.update("DELETE FROM revoked_login_session WHERE member_id=?", id);
			members.deleteById(id);
		}
	}

	@Test
	void updatesPasswordAndInvalidatesAllFamiliesThenAllowsSameSecondLoginAndRenewal() {
		var earlier = issue(member, OLD_PASSWORD);
		var current = issue(member, OLD_PASSWORD);
		var rotated = renewals.renew(current.refreshToken());
		Member other = member(false);
		var unrelated = issue(other, OLD_PASSWORD);

		updates.update(member.getId(), token, NEW_PASSWORD);
		var saved = members.findById(member.getId()).orElseThrow();
		assertTrue(passwords.matches(NEW_PASSWORD, saved.getPasswordHash()));
		assertFalse(passwords.matches(OLD_PASSWORD, saved.getPasswordHash()));
		assertFalse(saved.getPasswordHash().contains(NEW_PASSWORD));
		assertEquals(member.getEmail(), saved.getEmail());
		assertEquals(member.getName(), saved.getName());
		assertEquals(1, saved.getPasswordVersion());
		assertNotNull(verifications.findById(proof.getId()).orElseThrow().getConsumedAt());
		for (var old : List.of(earlier, current, rotated)) {
			assertTrue(sessions.authenticate(old.accessToken()).isEmpty());
			assertSame(AuthErrorCode.INVALID_REFRESH_TOKEN,
					assertThrows(AuthException.class, () -> renewals.renew(old.refreshToken())).getBaseErrorCode());
		}
		assertTrue(sessions.authenticate(unrelated.accessToken()).isPresent());
		assertThrows(AuthException.class, () -> issue(member, OLD_PASSWORD));
		var fresh = issue(member, NEW_PASSWORD);
		assertEquals(1, jwt.verify(fresh.accessToken(), "access").orElseThrow().passwordVersion());
		assertEquals(1, jwt.verify(fresh.refreshToken(), "refresh").orElseThrow().passwordVersion());
		var renewed = renewals.renew(fresh.refreshToken());
		assertTrue(sessions.authenticate(renewed.accessToken()).isPresent());
		logout.logout(rotated.refreshToken());
		assertTrue(sessions.authenticate(renewed.accessToken()).isPresent());
	}

	@Test
	void legacyAccessRemainsValidOnlyUntilThePasswordChanges() throws Exception {
		var issued = issue(member, OLD_PASSWORD);
		var parsed = SignedJWT.parse(issued.accessToken());
		var claims = new HashMap<>(parsed.getJWTClaimsSet().toJSONObject());
		claims.remove("password_version");
		var legacy = new SignedJWT(parsed.getHeader(), JWTClaimsSet.parse(claims));
		legacy.sign(new MACSigner(Base64.getDecoder().decode("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=")));
		assertEquals(0, jwt.verify(legacy.serialize(), "access").orElseThrow().passwordVersion());
		assertTrue(sessions.authenticate(legacy.serialize()).isPresent());
		updates.update(member.getId(), token, NEW_PASSWORD);
		assertTrue(sessions.authenticate(legacy.serialize()).isEmpty());
	}

	@Test
	void previouslyValidatedOldPasswordCannotIssueANewSessionAfterUpdate() {
		var validated = credentials.validateMember(member.getEmail(), OLD_PASSWORD);
		updates.update(member.getId(), token, NEW_PASSWORD);
		assertSame(AuthErrorCode.INVALID_LOGIN_CREDENTIALS,
				assertThrows(AuthException.class, () -> sessions.issue(validated)).getBaseErrorCode());
	}

	@Test
	void oldCredentialLookupDoesNotKeepAManagedMemberAcrossTransactions() throws Exception {
		try (var pool = Executors.newSingleThreadExecutor()) {
			new TransactionTemplate(transactions).executeWithoutResult(status -> {
				var validated = credentials.validateMember(member.getEmail(), OLD_PASSWORD);
				try {
					pool.submit(() -> updates.update(member.getId(), token, NEW_PASSWORD)).get();
				} catch (Exception failure) {
					throw new AssertionError(failure);
				}
				assertThrows(AuthException.class, () -> sessions.issue(validated));
				status.setRollbackOnly();
			});
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {"short", "OnlyLettersPassword", "HasDigits123456", "Bad Password123!"})
	void invalidNewPasswordDoesNotConsumeProofOrEndLogin(String password) {
		var issued = issue(member, OLD_PASSWORD);
		expect(AuthErrorCode.INVALID_SIGNUP_PASSWORD, token, password);
		unchanged(issued);
	}

	@Test
	void rejectsCurrentPasswordButKeepsProofAvailableForADifferentPassword() {
		var issued = issue(member, OLD_PASSWORD);
		expect(AuthErrorCode.PASSWORD_UNCHANGED, token, OLD_PASSWORD);
		unchanged(issued);
		updates.update(member.getId(), token, NEW_PASSWORD);
	}

	@Test
	void rejectsNullMalformedAndMismatchedProofs() {
		var issued = issue(member, OLD_PASSWORD);
		for (String invalid : new String[] {null, "", "short", tokens.generate()})
			expect(AuthErrorCode.EMAIL_VERIFICATION_INVALID, invalid, NEW_PASSWORD);
		unchanged(issued);
	}

	@Test
	void rejectsExpiredProofAtTheExactBoundary() {
		when(clock.instant()).thenReturn(NOW.plusSeconds(600));
		expect(AuthErrorCode.EMAIL_VERIFICATION_TOKEN_EXPIRED, token, NEW_PASSWORD);
		assertNull(verifications.findById(proof.getId()).orElseThrow().getConsumedAt());
	}

	@Test
	void rejectsProofThatExpiresWhileTheNewHashIsBeingComputed() {
		when(clock.instant()).thenReturn(NOW, NOW.plusSeconds(600));
		expect(AuthErrorCode.EMAIL_VERIFICATION_TOKEN_EXPIRED, token, NEW_PASSWORD);
		assertEquals(storedHash, members.findById(member.getId()).orElseThrow().getPasswordHash());
		assertNull(verifications.findById(proof.getId()).orElseThrow().getConsumedAt());
	}

	@Test
	void acceptsValidProofAfterTheCodeItselfHasExpired() {
		when(clock.instant()).thenReturn(NOW.plusSeconds(301));
		updates.update(member.getId(), token, NEW_PASSWORD);
		assertNotNull(verifications.findById(proof.getId()).orElseThrow().getConsumedAt());
	}

	@Test
	void rejectsAnotherEmailsProofAndSignupPurposeProof() {
		Member other = member(false);
		String otherToken = tokens.generate();
		proof(other, VerificationPurpose.PASSWORD_RESET, otherToken);
		expect(AuthErrorCode.EMAIL_VERIFICATION_INVALID, otherToken, NEW_PASSWORD);
		verifications.deleteById(proof.getId());
		String signupToken = tokens.generate();
		proof(member, VerificationPurpose.SIGNUP, signupToken);
		expect(AuthErrorCode.EMAIL_VERIFICATION_INVALID, signupToken, NEW_PASSWORD);
	}

	@Test
	void rejectsOlderProofAfterANewerRequestExists() {
		proof(member, VerificationPurpose.PASSWORD_RESET, tokens.generate());
		expect(AuthErrorCode.EMAIL_VERIFICATION_INVALID, token, NEW_PASSWORD);
	}

	@Test
	void rejectsUnsentAndUnconfirmedProofs() {
		jdbc.update("UPDATE email_verification SET last_sent_at=NULL WHERE id=?", proof.getId());
		expect(AuthErrorCode.EMAIL_VERIFICATION_INVALID, token, NEW_PASSWORD);
		jdbc.update("UPDATE email_verification SET last_sent_at=?,verified_at=NULL WHERE id=?",
				Timestamp.from(NOW), proof.getId());
		expect(AuthErrorCode.EMAIL_VERIFICATION_INVALID, token, NEW_PASSWORD);
	}

	@Test
	void rejectsAProofFromBeforeTheCurrentAccountWasCreated() {
		jdbc.update("UPDATE member SET created_at=? WHERE id=?", Timestamp.from(NOW.plusSeconds(1)), member.getId());
		expect(AuthErrorCode.EMAIL_VERIFICATION_INVALID, token, NEW_PASSWORD);
	}

	@Test
	void proofIsSingleUse() {
		updates.update(member.getId(), token, NEW_PASSWORD);
		expect(AuthErrorCode.EMAIL_VERIFICATION_INVALID, token, "AnotherPassword789!");
		assertEquals(1, members.findById(member.getId()).orElseThrow().getPasswordVersion());
	}

	@ParameterizedTest
	@ValueSource(strings = {"SUSPENDED", "DELETED"})
	void restrictedAccountsCannotChangePasswords(String status) {
		jdbc.update("UPDATE member SET status=? WHERE id=?", status, member.getId());
		expect(AuthErrorCode.LOGIN_ACCOUNT_RESTRICTED, token, NEW_PASSWORD);
	}

	@Test
	void rejectsWithdrawnAndGoogleOnlyAccounts() {
		jdbc.update("UPDATE member SET withdrawn_at=? WHERE id=?", Timestamp.from(NOW), member.getId());
		expect(AuthErrorCode.LOGIN_ACCOUNT_RESTRICTED, token, NEW_PASSWORD);
		var google = member(true);
		assertSame(AuthErrorCode.PASSWORD_RESET_NOT_ALLOWED, assertThrows(AuthException.class,
				() -> updates.update(google.getId(), token, NEW_PASSWORD)).getBaseErrorCode());
		assertNull(members.findById(google.getId()).orElseThrow().getPasswordHash());
	}

	@Test
	void failureAtCommitRollsBackPasswordProofAndSessionTogether() {
		var issued = issue(member, OLD_PASSWORD);
		var previousSession = jdbc.queryForMap("SELECT * FROM refresh_token WHERE member_id=?", member.getId());
		String trigger = "password_failure_" + UUID.randomUUID().toString().replace("-", "");
		jdbc.execute("CREATE FUNCTION " + trigger + "() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
				+ "IF NEW.id=" + member.getId() + " AND NEW.password_version>OLD.password_version THEN "
				+ "RAISE EXCEPTION 'test password commit failure'; END IF; RETURN NEW; END $$");
		jdbc.execute("CREATE CONSTRAINT TRIGGER " + trigger + " AFTER UPDATE ON member "
				+ "DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION " + trigger + "()");
		try {
			assertThrows(RuntimeException.class, () -> updates.update(member.getId(), token, NEW_PASSWORD));
			unchanged(issued);
			assertEquals(previousSession,
					jdbc.queryForMap("SELECT * FROM refresh_token WHERE member_id=?", member.getId()));
		} finally {
			jdbc.execute("DROP TRIGGER " + trigger + " ON member");
			jdbc.execute("DROP FUNCTION " + trigger + "()");
		}
		updates.update(member.getId(), token, NEW_PASSWORD);
	}

	@Test
	void concurrentUpdatesConsumeTheProofOnlyOnce() throws Exception {
		try (var pool = Executors.newFixedThreadPool(2)) {
			Callable<Boolean> change = () -> {
				try {
					updates.update(member.getId(), token, NEW_PASSWORD);
					return true;
				} catch (AuthException invalid) {
					assertSame(AuthErrorCode.EMAIL_VERIFICATION_INVALID, invalid.getBaseErrorCode());
					return false;
				}
			};
			int succeeded = 0;
			for (var result : pool.invokeAll(List.of(change, change)))
				if (result.get())
					succeeded++;
			assertEquals(1, succeeded);
		}
		assertEquals(1, members.findById(member.getId()).orElseThrow().getPasswordVersion());
	}

	@Test
	void concurrentRenewalCannotKeepAnOldPasswordSessionAlive() throws Exception {
		var original = issue(member, OLD_PASSWORD);
		try (var pool = Executors.newFixedThreadPool(2)) {
			var rotated = pool.submit(() -> {
				try {
					return renewals.renew(original.refreshToken());
				} catch (AuthException rejected) {
					assertSame(AuthErrorCode.INVALID_REFRESH_TOKEN, rejected.getBaseErrorCode());
					return null;
				}
			});
			pool.submit(() -> updates.update(member.getId(), token, NEW_PASSWORD)).get();
			var result = rotated.get();
			if (result != null) {
				assertTrue(sessions.authenticate(result.accessToken()).isEmpty());
				assertThrows(AuthException.class, () -> renewals.renew(result.refreshToken()));
			}
		}
		assertTrue(sessions.authenticate(original.accessToken()).isEmpty());
	}

	private void unchanged(LoginSessionService.IssuedLogin issued) {
		var saved = members.findById(member.getId()).orElseThrow();
		assertEquals(storedHash, saved.getPasswordHash());
		assertEquals(0, saved.getPasswordVersion());
		assertNull(verifications.findById(proof.getId()).orElseThrow().getConsumedAt());
		assertTrue(sessions.authenticate(issued.accessToken()).isPresent());
	}

	private void expect(AuthErrorCode code, String proofToken, String password) {
		assertSame(code, assertThrows(AuthException.class,
				() -> updates.update(member.getId(), proofToken, password)).getBaseErrorCode());
	}

	private LoginSessionService.IssuedLogin issue(Member account, String password) {
		return login.login(new EmailLoginRequest(account.getEmail(), password, null));
	}

	private Member member(boolean google) {
		String email = "password-update-" + UUID.randomUUID() + "@example.invalid";
		var account = members.saveAndFlush(google ? Member.createGoogle(email, "회원")
				: Member.createLocal(email, "회원", storedHash));
		memberIds.add(account.getId());
		jdbc.update("UPDATE member SET created_at=? WHERE id=?", Timestamp.from(NOW.minusSeconds(60)), account.getId());
		return account;
	}

	private EmailVerification proof(Member account, VerificationPurpose purpose, String proofToken) {
		var verification =
				EmailVerification.request(account.getEmail(), purpose, "fixture-code-hash", NOW.plusSeconds(300));
		verification.markSent(NOW);
		verification.markVerified(tokens.hash(proofToken), NOW, NOW.plusSeconds(600));
		verification = verifications.saveAndFlush(verification);
		proofIds.add(verification.getId());
		return verification;
	}
}
