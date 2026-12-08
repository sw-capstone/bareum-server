package com.bareum.server.domain.auth.controller;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.net.URI;
import java.net.http.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.bareum.server.domain.auth.dto.request.*;
import com.bareum.server.domain.auth.entity.EmailVerification;
import com.bareum.server.domain.auth.enums.VerificationPurpose;
import com.bareum.server.domain.auth.repository.EmailVerificationRepository;
import com.bareum.server.domain.auth.service.*;
import com.bareum.server.domain.member.entity.Member;
import com.bareum.server.domain.member.repository.MemberRepository;

import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
	properties = {
		"auth.email-verification.minimum-send-interval-seconds=60",
		"auth.email-verification.max-sends-per-hour=5",
		"auth.email-verification.max-sends-per-day=20",
		"auth.email-verification.max-verification-attempts=5",
		"auth.email-verification.password-reset-code-ttl-seconds=300",
		"auth.email-verification.password-reset-verification-ttl-seconds=600",
		"auth.email-verification.outbox.encryption-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
		"auth.email-verification.outbox.enabled=true",
		"auth.email-verification.outbox.poll-delay-ms=3600000"
	})
class AccountPasswordIntegrationTests {
	private static final Instant NOW = Instant.parse("2026-12-02T00:00:00Z");
	private static final String PATH = "/api/v1/auth/password";
	private static final String VERIFY = PATH + "/email-verification";
	private static final String OLD = String.join("", "Previous", "Password", "123!");
	private static final String NEXT = String.join("", "Updated", "Password", "456!");
	private static String hash;
	private final HttpClient client = HttpClient.newHttpClient();
	private final List<Member> accounts = new ArrayList<>();
	@LocalServerPort
	private int port;
	@Autowired
	private MemberRepository members;
	@Autowired
	private EmailVerificationRepository verifications;
	@Autowired
	private PasswordHashService passwords;
	@Autowired
	private EmailVerificationTokenGenerator proofs;
	@Autowired
	private EmailOutboxWorker worker;
	@Autowired
	private EmailLoginService login;
	@Autowired
	private LoginSessionService sessions;
	@Autowired
	private LoginJwtService jwt;
	@Autowired
	private LoginTokenGenerator loginTokens;
	@Autowired
	private TokenRenewService renewals;
	@Autowired
	private JdbcTemplate jdbc;
	@Autowired
	private JsonMapper mapper;
	@MockitoBean
	private Clock clock;
	@MockitoBean
	private EmailVerificationMailSender sender;
	@MockitoBean
	private EmailVerificationCodeGenerator codes;
	private Member member;
	private String access;

	@BeforeEach
	void setUp() {
		when(clock.instant()).thenReturn(NOW);
		when(codes.generate()).thenReturn("123456", "654321");
		if (hash == null)
			hash = passwords.hash(OLD);
		member = account(false);
		access = access(member);
	}

	@AfterEach
	void cleanUp() {
		for (var member : accounts) {
			String email = member.getEmail();
			jdbc.update("DELETE FROM email_verification_send_log WHERE email=?", email);
			jdbc.update("DELETE FROM email_verification_outbox WHERE email=?", email);
			jdbc.update("DELETE FROM email_verification WHERE email=?", email);
			jdbc.update("DELETE FROM login_request_window WHERE email_key=?",
					loginTokens.hash("login-limit", jdbc.queryForObject("SELECT upper(?)", String.class, email)));
			jdbc.update("DELETE FROM refresh_token WHERE member_id=?", member.getId());
			jdbc.update("DELETE FROM revoked_login_session WHERE member_id=?", member.getId());
			members.deleteById(member.getId());
		}
	}

	@Test
	void fixesEveryStepToTheLoggedInAccountAndEndsAllItsLoginsAfterSuccess() throws Exception {
		var other = account(false);
		var original = login.login(new EmailLoginRequest(member.getEmail(), OLD, null));
		access = original.accessToken();
		var otherLogin = login.login(new EmailLoginRequest(other.getEmail(), OLD, null));
		var sent = call("POST", VERIFY,
				mapper.writeValueAsString(Map.of("email", other.getEmail(), "purpose", "SIGNUP")), access);
		assertEquals(202, sent.statusCode(), sent.body());
		assertEquals("PENDING", mapper.readTree(sent.body()).path("status").asString());
		assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM email_verification WHERE email=?", Integer.class,
				other.getEmail()));
		assertTrue(worker.runOnce());
		assertEquals("SENT",
				mapper.readTree(call("GET", sent.headers().firstValue("Location").orElseThrow(), null, null).body())
						.path("status")
						.asString());
		var verified = call("POST", VERIFY + "/code",
				mapper.writeValueAsString(Map.of("code", "123456", "email", other.getEmail())), access);
		assertEquals(200, verified.statusCode(), verified.body());
		String proof = mapper.readTree(verified.body()).path("verificationToken").asString();
		var result = call("PATCH", PATH, mapper.writeValueAsString(Map.of("verificationToken", proof, "password", NEXT,
				"email", other.getEmail(), "memberId", other.getId())), access);
		assertEquals(204, result.statusCode(), result.body());
		assertEquals("", result.body());
		assertEquals("no-store", result.headers().firstValue("Cache-Control").orElseThrow());
		assertEquals(2, result.headers().allValues("Set-Cookie").stream().filter(c -> c.contains("Max-Age=0")).count());
		assertTrue(sessions.authenticate(access).isEmpty());
		assertThrows(com.bareum.server.domain.auth.exception.AuthException.class,
				() -> renewals.renew(original.refreshToken()));
		assertThrows(com.bareum.server.domain.auth.exception.AuthException.class,
				() -> login.login(new EmailLoginRequest(member.getEmail(), OLD, null)));
		assertTrue(
				sessions.authenticate(login.login(new EmailLoginRequest(member.getEmail(), NEXT, null)).accessToken())
						.isPresent());
		assertTrue(sessions.authenticate(otherLogin.accessToken()).isPresent());
		assertTrue(passwords.matches(OLD, members.findById(other.getId()).orElseThrow().getPasswordHash()));
		assertEquals(401, call("GET", "/api/v1/auth/me", null, access).statusCode());
	}

	@Test
	void unchangedPasswordCanBeRetriedWithoutEndingLoginOrConsumingProof() throws Exception {
		String proof = proof(member, VerificationPurpose.PASSWORD_RESET);
		problem(change(proof, OLD), 400, "AUTH-0031");
		assertTrue(sessions.authenticate(access).isPresent());
		assertNull(latest().getConsumedAt());
		assertEquals(204, change(proof, NEXT).statusCode());
	}

	@Test
	void rejectsOtherAccountsProofSignupProofAndExpiredProof() throws Exception {
		problem(change(proof(account(false), VerificationPurpose.PASSWORD_RESET), NEXT), 400, "AUTH-0007");
		problem(change(proof(member, VerificationPurpose.SIGNUP), NEXT), 400, "AUTH-0007");
		String proof = proof(member, VerificationPurpose.PASSWORD_RESET);
		when(clock.instant()).thenReturn(NOW.plusSeconds(600));
		problem(change(proof, NEXT), 400, "AUTH-0013");
		assertNull(latest().getConsumedAt());
	}

	@Test
	void rejectsProofReuseEvenAfterLoggingInWithTheNewPassword() throws Exception {
		String proof = proof(member, VerificationPurpose.PASSWORD_RESET);
		assertEquals(204, change(proof, NEXT).statusCode());
		access = login.login(new EmailLoginRequest(member.getEmail(), NEXT, null)).accessToken();
		problem(change(proof, NEXT), 400, "AUTH-0007");
	}

	@Test
	void resendKeepsTheRecipientAndInvalidatesThePreviousCode() throws Exception {
		assertEquals(202, call("POST", VERIFY, null, access).statusCode());
		assertTrue(worker.runOnce());
		when(clock.instant()).thenReturn(NOW.plusSeconds(61));
		assertEquals(202,
				call("POST", VERIFY + "/resend", "{\"email\":\"another@example.invalid\"}", access).statusCode());
		assertTrue(worker.runOnce());
		problem(call("POST", VERIFY + "/code", "{\"code\":\"123456\"}", access), 400, "AUTH-0009");
		assertEquals(200, call("POST", VERIFY + "/code", "{\"code\":\"654321\"}", access).statusCode());
		assertEquals(member.getEmail(), latest().getEmail());
	}

	@Test
	void exposesPasswordOwnershipAndBlocksGoogleOnlyAccountsAtEveryStep() throws Exception {
		assertTrue(
				mapper.readTree(call("GET", "/api/v1/auth/me", null, access).body()).path("hasPassword").asBoolean());
		var google = account(true);
		access = access(google);
		assertFalse(
				mapper.readTree(call("GET", "/api/v1/auth/me", null, access).body()).path("hasPassword").asBoolean());
		problem(call("POST", VERIFY, null, access), 400, "AUTH-0003");
		proof(google, VerificationPurpose.PASSWORD_RESET);
		problem(call("POST", VERIFY + "/resend", null, access), 400, "AUTH-0003");
		problem(call("POST", VERIFY + "/code", "{\"code\":\"123456\"}", access), 400, "AUTH-0003");
		problem(change(proof(google, VerificationPurpose.PASSWORD_RESET), NEXT), 400, "AUTH-0003");
		assertNull(members.findById(google.getId()).orElseThrow().getPasswordHash());
	}

	@ParameterizedTest
	@ValueSource(strings = {"", "invalid"})
	void requiresAuthenticationForAllSettingsOperations(String bearer) throws Exception {
		for (String path : List.of(VERIFY, VERIFY + "/resend", VERIFY + "/code", PATH)) {
			String method = path.equals(PATH) ? "PATCH" : "POST";
			assertEquals(bearer.isEmpty() ? 403 : 401,
					call(method, path, "{}", bearer.isEmpty() ? null : bearer).statusCode());
		}
	}

	@Test
	void blocksExpiredAndRestrictedLoginsBeforeSendingMail() throws Exception {
		when(clock.instant()).thenReturn(NOW.plusSeconds(901));
		assertEquals(401, call("POST", VERIFY, null, access).statusCode());
		when(clock.instant()).thenReturn(NOW);
		jdbc.update("UPDATE member SET status='SUSPENDED' WHERE id=?", member.getId());
		assertEquals(401, call("POST", VERIFY, null, access).statusCode());
		verifyNoInteractions(sender);
	}

	@Test
	void limitsSendingAndRejectsInvalidInputWithoutChangingThePassword() throws Exception {
		assertEquals(202, call("POST", VERIFY, null, access).statusCode());
		assertTrue(worker.runOnce());
		problem(call("POST", VERIFY, null, access), 429, "AUTH-0004");
		assertEquals(400, call("POST", VERIFY + "/code", "{\"code\":\"bad\"}", access).statusCode());
		problem(call("PATCH", PATH, "{}", access), 400, "COMMON-0002");
		assertEquals(0, members.findById(member.getId()).orElseThrow().getPasswordVersion());
	}

	@Test
	void documentsAuthenticatedRoutesWithoutEmailOrCurrentPasswordInput() throws Exception {
		var doc = mapper.readTree(call("GET", "/v3/api-docs", null, null).body());
		for (String path : List.of(VERIFY, VERIFY + "/resend", VERIFY + "/code", PATH)) {
			var operation = doc.path("paths").path(path).path(path.equals(PATH) ? "patch" : "post");
			assertTrue(operation.path("security").get(0).has("bearerAuth"));
		}
		var badRequest = doc.path("paths")
				.path(PATH)
				.path("patch")
				.path("responses")
				.path("400")
				.path("content")
				.path("application/problem+json");
		assertEquals("#/components/schemas/BadRequestProblemDetail", badRequest.path("schema").path("$ref").asString());
		assertEquals("#/components/examples/ValidationFailed",
				badRequest.path("examples").path("ValidationFailed").path("$ref").asString());
		assertEquals("COMMON-0002", doc.at("/components/examples/ValidationFailed/value/code").asString());
		var fields = doc.at("/components/schemas/PasswordChangeRequest/properties");
		assertFalse(fields.has("email"));
		assertFalse(fields.has("currentPassword"));
		assertTrue(fields.path("password").path("writeOnly").asBoolean());
		assertFalse(new PasswordChangeRequest("private-proof", NEXT).toString().contains(NEXT));
		assertFalse(new PasswordChangeCodeRequest("123456").toString().contains("123456"));
	}

	private Member account(boolean google) {
		String email = "account-password-" + UUID.randomUUID() + "@example.invalid";
		var m = members.saveAndFlush(google ? Member.createGoogle(email, "회원") : Member.createLocal(email, "회원", hash));
		accounts.add(m);
		jdbc.update("UPDATE member SET created_at=? WHERE id=?", Timestamp.from(NOW.minusSeconds(60)), m.getId());
		return m;
	}

	private String access(Member m) {
		return jwt.issue("access", m.getId(), UUID.randomUUID(), NOW, NOW.plusSeconds(900), m.getPasswordVersion());
	}

	private String proof(Member m, VerificationPurpose purpose) {
		String token = proofs.generate();
		var v = EmailVerification.request(m.getEmail(), purpose, "fixture-code-hash", NOW.plusSeconds(300));
		v.markSent(NOW);
		v.markVerified(proofs.hash(token), NOW, NOW.plusSeconds(600));
		verifications.saveAndFlush(v);
		return token;
	}

	private EmailVerification latest() {
		return verifications
				.findFirstByEmailIgnoreCaseAndPurposeOrderByIdDesc(member.getEmail(),
						VerificationPurpose.PASSWORD_RESET)
				.orElseThrow();
	}

	private HttpResponse<String> change(String proof, String password) throws Exception {
		return call("PATCH", PATH, mapper.writeValueAsString(Map.of("verificationToken", proof, "password", password)),
				access);
	}

	private void problem(HttpResponse<String> response, int status, String code) {
		assertEquals(status, response.statusCode(), response.body());
		assertEquals(code, mapper.readTree(response.body()).path("code").asString());
		assertTrue(response.headers().allValues("Set-Cookie").isEmpty());
		assertFalse(response.body().contains(NEXT));
	}

	private HttpResponse<String> call(String method, String path, String body, String access) throws Exception {
		var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
		if (access != null)
			b.header("Authorization", "Bearer " + access);
		if (body != null)
			b.header("Content-Type", "application/json");
		return client.send(b
				.method(method,
						body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
				.build(), HttpResponse.BodyHandlers.ofString());
	}
}
