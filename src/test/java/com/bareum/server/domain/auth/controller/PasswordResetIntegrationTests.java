package com.bareum.server.domain.auth.controller;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.bareum.server.domain.auth.dto.request.EmailLoginRequest;
import com.bareum.server.domain.auth.dto.request.PasswordResetRequest;
import com.bareum.server.domain.auth.entity.EmailVerification;
import com.bareum.server.domain.auth.enums.VerificationPurpose;
import com.bareum.server.domain.auth.repository.EmailVerificationRepository;
import com.bareum.server.domain.auth.service.*;
import com.bareum.server.domain.member.entity.Member;
import com.bareum.server.domain.member.repository.MemberRepository;

import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
	properties = {
		"auth.login.allowed-origins=https://web.example.invalid",
		"auth.email-verification.outbox.enabled=false",
		"auth.email-verification.max-verification-attempts=5",
		"auth.email-verification.password-reset-verification-ttl-seconds=600"
	})
class PasswordResetIntegrationTests {
	private static final Instant NOW = Instant.parse("2026-12-01T00:00:00Z");
	private static final String PATH = "/api/v1/auth/password/reset";
	private static final String OLD = String.join("", "Previous", "Password", "123!");
	private static final String NEXT = String.join("", "Updated", "Password", "456!");
	private static String hash;
	private final HttpClient client = HttpClient.newHttpClient();
	private final List<Long> ids = new ArrayList<>();
	private final List<Long> proofIds = new ArrayList<>();
	@LocalServerPort
	private int port;
	@Autowired
	private MemberRepository members;
	@Autowired
	private EmailVerificationRepository verifications;
	@Autowired
	private EmailVerificationCodeHasher codes;
	@Autowired
	private EmailVerificationTokenGenerator tokens;
	@Autowired
	private PasswordHashService passwords;
	@Autowired
	private EmailLoginService login;
	@Autowired
	private LoginSessionService sessions;
	@Autowired
	private TokenRenewService renewals;
	@Autowired
	private LoginTokenGenerator loginTokens;
	@Autowired
	private JdbcTemplate jdbc;
	@Autowired
	private JsonMapper mapper;
	@MockitoBean
	private Clock clock;
	private Member member;
	private String proof;

	@BeforeEach
	void setUp() {
		when(clock.instant()).thenReturn(NOW);
		if (hash == null)
			hash = passwords.hash(OLD);
		member = account(false);
		proof = proof(member, VerificationPurpose.PASSWORD_RESET);
	}

	@AfterEach
	void cleanUp() {
		for (long id : proofIds)
			verifications.deleteById(id);
		for (long id : ids) {
			String email = members.findEmailById(id).orElseThrow();
			jdbc.update("DELETE FROM login_request_window WHERE email_key=?",
					loginTokens.hash("login-limit", jdbc.queryForObject("SELECT upper(?)", String.class, email)));
			jdbc.update("DELETE FROM refresh_token WHERE member_id=?", id);
			jdbc.update("DELETE FROM revoked_login_session WHERE member_id=?", id);
			members.deleteById(id);
		}
	}

	@Test
	void resetsWithoutLoginUsingTheRealCodeConfirmationAndInvalidatesExistingTokens() throws Exception {
		verifications.deleteById(proofIds.getFirst());
		var pending = EmailVerification.request(member.getEmail(), VerificationPurpose.PASSWORD_RESET,
				codes.hash(member.getEmail(), VerificationPurpose.PASSWORD_RESET, "123456"), NOW.plusSeconds(300));
		pending.markSent(NOW);
		pending = verifications.saveAndFlush(pending);
		proofIds.add(pending.getId());
		var confirmed = request("POST", "/api/v1/auth/email-verification/code", mapper.writeValueAsString(Map.of(
				"email", member.getEmail(), "purpose", "PASSWORD_RESET", "code", "123456")));
		assertEquals(200, confirmed.statusCode(), confirmed.body());
		String verified = mapper.readTree(confirmed.body()).path("verificationToken").asString();
		var previous = login.login(new EmailLoginRequest(member.getEmail(), OLD, null));
		var response = request("PATCH", PATH, body(member.getEmail().toUpperCase(Locale.ROOT), verified, NEXT),
				"Authorization", "Bearer expired", "Cookie", "bareum_refresh=" + previous.refreshToken());
		assertEquals(204, response.statusCode(), response.body());
		assertEquals("", response.body());
		assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
		for (String cookie : List.of("bareum_refresh", "XSRF-TOKEN"))
			assertTrue(response.headers()
					.allValues("Set-Cookie")
					.stream()
					.anyMatch(c -> c.startsWith(cookie + "=;") && c.contains("Max-Age=0")
							&& c.contains("Path=/api/v1/auth")));
		assertTrue(sessions.authenticate(previous.accessToken()).isEmpty());
		assertThrows(RuntimeException.class, () -> renewals.renew(previous.refreshToken()));
		assertThrows(RuntimeException.class, () -> login.login(new EmailLoginRequest(member.getEmail(), OLD, null)));
		assertNotNull(login.login(new EmailLoginRequest(member.getEmail(), NEXT, null)).accessToken());
		assertNotNull(verifications.findById(pending.getId()).orElseThrow().getConsumedAt());
		problem(request("PATCH", PATH, body(member.getEmail(), verified, NEXT)), 400, "AUTH-0007");
	}

	@Test
	void unchangedPasswordKeepsTheProofAndSessionForARetry() throws Exception {
		var previous = login.login(new EmailLoginRequest(member.getEmail(), OLD, null));
		problem(reset(member.getEmail(), proof, OLD), 400, "AUTH-0031");
		assertTrue(sessions.authenticate(previous.accessToken()).isPresent());
		assertNull(verifications.findById(proofIds.getFirst()).orElseThrow().getConsumedAt());
		assertEquals(204, reset(member.getEmail(), proof, NEXT).statusCode());
	}

	@Test
	void rejectsExpiredAndMismatchedProofs() throws Exception {
		problem(reset(member.getEmail(), tokens.generate(), NEXT), 400, "AUTH-0007");
		problem(reset(member.getEmail(), proof(account(false), VerificationPurpose.PASSWORD_RESET), NEXT), 400,
				"AUTH-0007");
		when(clock.instant()).thenReturn(NOW.plusSeconds(600));
		problem(reset(member.getEmail(), proof, NEXT), 400, "AUTH-0013");
		assertTrue(passwords.matches(OLD, members.findById(member.getId()).orElseThrow().getPasswordHash()));
	}

	@Test
	void signupProofCannotResetAPassword() throws Exception {
		problem(reset(member.getEmail(), proof(member, VerificationPurpose.SIGNUP), NEXT), 400, "AUTH-0007");
	}

	@Test
	void reportsUnknownGoogleOnlyAndRestrictedAccounts() throws Exception {
		problem(reset("missing-" + UUID.randomUUID() + "@example.invalid", proof, NEXT), 404, "AUTH-0002");
		var google = account(true);
		problem(reset(google.getEmail(), proof, NEXT), 400, "AUTH-0003");
		jdbc.update("UPDATE member SET status='SUSPENDED' WHERE id=?", member.getId());
		problem(reset(member.getEmail(), proof, NEXT), 403, "AUTH-0016");
	}

	@ParameterizedTest
	@ValueSource(strings = {"{}", "null", "{", "{\"email\":\"bad\"}"})
	void invalidBodiesCannotChangePasswords(String body) throws Exception {
		assertEquals(400, request("PATCH", PATH, body).statusCode());
		assertEquals(0, members.findById(member.getId()).orElseThrow().getPasswordVersion());
	}

	@Test
	void rejectsInvalidPasswordAndMalformedProofWithoutConsumingTheValidProof() throws Exception {
		problem(reset(member.getEmail(), proof, "OnlyLettersPassword"), 400, "AUTH-0012");
		assertEquals(400, reset(member.getEmail(), "bad", NEXT).statusCode());
		assertNull(verifications.findById(proofIds.getFirst()).orElseThrow().getConsumedAt());
	}

	@Test
	void rejectsUntrustedOriginButAllowsTheConfiguredFrontend() throws Exception {
		assertEquals(403,
				request("PATCH", PATH, body(member.getEmail(), proof, NEXT), "Origin", "https://other.example.invalid")
						.statusCode());
		assertEquals(0, members.findById(member.getId()).orElseThrow().getPasswordVersion());
		var preflight = request("OPTIONS", PATH, null, "Origin", "https://web.example.invalid",
				"Access-Control-Request-Method", "PATCH", "Access-Control-Request-Headers", "content-type");
		assertEquals(200, preflight.statusCode());
		assertEquals(204,
				request("PATCH", PATH, body(member.getEmail(), proof, NEXT), "Origin", "https://web.example.invalid")
						.statusCode());
	}

	@Test
	void publishesThePublicContractAndRedactsSecrets() throws Exception {
		var document = mapper.readTree(request("GET", "/v3/api-docs", null).body());
		var operation = document.path("paths").path(PATH).path("patch");
		assertTrue(operation.path("responses").has("204"));
		assertFalse(operation.path("responses").path("204").has("content"));
		assertFalse(operation.has("security"));
		var properties = document.at("/components/schemas/PasswordResetRequest/properties");
		assertTrue(properties.path("password").path("writeOnly").asBoolean());
		assertTrue(properties.path("verificationToken").path("writeOnly").asBoolean());
		String printed = new PasswordResetRequest(member.getEmail(), proof, NEXT).toString();
		assertFalse(printed.contains(proof));
		assertFalse(printed.contains(NEXT));
	}

	private Member account(boolean google) {
		String email = "Reset-" + UUID.randomUUID() + "@example.invalid";
		var account =
				members.saveAndFlush(google ? Member.createGoogle(email, "회원") : Member.createLocal(email, "회원", hash));
		ids.add(account.getId());
		jdbc.update("UPDATE member SET created_at=? WHERE id=?", Timestamp.from(NOW.minusSeconds(60)), account.getId());
		return account;
	}

	private String proof(Member account, VerificationPurpose purpose) {
		String token = tokens.generate();
		var proof = EmailVerification.request(account.getEmail(), purpose, "fixture-code-hash", NOW.plusSeconds(300));
		proof.markSent(NOW);
		proof.markVerified(tokens.hash(token), NOW, NOW.plusSeconds(600));
		proofIds.add(verifications.saveAndFlush(proof).getId());
		return token;
	}

	private String body(String email, String proof, String password) {
		return mapper.writeValueAsString(Map.of("email", email, "verificationToken", proof, "password", password));
	}

	private HttpResponse<String> reset(String email, String proof, String password) throws Exception {
		return request("PATCH", PATH, body(email, proof, password));
	}

	private void problem(HttpResponse<String> response, int status, String code) {
		assertEquals(status, response.statusCode(), response.body());
		assertEquals(code, mapper.readTree(response.body()).path("code").asString());
		assertTrue(response.headers().allValues("Set-Cookie").isEmpty());
		assertFalse(response.body().contains(proof));
		assertFalse(response.body().contains(NEXT));
	}

	private HttpResponse<String> request(String method, String path, String body, String... headers) throws Exception {
		var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
		for (int i = 0; i < headers.length; i += 2)
			request.header(headers[i], headers[i + 1]);
		if (body != null)
			request.header("Content-Type", "application/json");
		return client
				.send(request
						.method(method,
								body == null ? HttpRequest.BodyPublishers.noBody()
										: HttpRequest.BodyPublishers.ofString(body))
						.build(), HttpResponse.BodyHandlers.ofString());
	}
}
