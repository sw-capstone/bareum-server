package com.bareum.server.domain.member;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.bareum.server.domain.auth.entity.EmailVerification;
import com.bareum.server.domain.auth.enums.VerificationPurpose;
import com.bareum.server.domain.auth.exception.AuthErrorCode;
import com.bareum.server.domain.auth.exception.AuthException;
import com.bareum.server.domain.auth.repository.EmailVerificationRepository;
import com.bareum.server.domain.auth.service.*;
import com.bareum.server.domain.member.entity.*;
import com.bareum.server.domain.member.enums.OAuthProvider;
import com.bareum.server.domain.member.repository.*;
import com.bareum.server.domain.member.service.*;
import com.bareum.server.domain.report.service.ReportIntakeMaintenanceService;
import com.bareum.server.domain.report.source.ReportSourceStore;

import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = {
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
@AutoConfigureMockMvc
class MemberWithdrawalIntegrationTests {
	private static final Instant NOW = Instant.parse("2026-12-16T12:00:00Z");
	private static final String PATH = "/api/v1/members/me";
	private static final String NONCE = PATH + "/withdrawal/google-nonce";
	private static final String VERIFY = PATH + "/withdrawal/email-verification";
	@Autowired
	private MockMvc mvc;
	@Autowired
	private JdbcTemplate jdbc;
	@Autowired
	private MemberRepository members;
	@Autowired
	private MemberAuthRepository connections;
	@Autowired
	private EmailVerificationRepository verifications;
	@Autowired
	private EmailVerificationTokenGenerator tokens;
	@Autowired
	private LoginJwtService jwt;
	@Autowired
	private LoginSessionService sessions;
	@Autowired
	private TokenRenewService renewals;
	@Autowired
	private EmailOutboxWorker worker;
	@Autowired
	private ReportIntakeMaintenanceService maintenance;
	@Autowired
	private com.bareum.server.domain.report.service.command.ReportIntakeCommandService intakes;
	@Autowired
	private MemberErasureService erasures;
	@Autowired
	private JsonMapper mapper;
	@MockitoBean
	private Clock clock;
	@MockitoBean
	private EmailVerificationCodeGenerator codes;
	@MockitoBean
	private EmailVerificationMailSender sender;
	@MockitoBean
	private GoogleIdTokenVerifier google;
	@MockitoBean
	private ReportSourceStore store;
	@MockitoSpyBean
	private MemberWithdrawalDataRepository data;
	private final List<Member> accounts = new ArrayList<>();
	private final List<String> subjects = new ArrayList<>();
	private Member member;
	private String bearer;

	@BeforeEach
	void setup() {
		when(clock.instant()).thenReturn(NOW);
		when(codes.generate()).thenReturn("123456", "654321");
		member = account(null, false);
		bearer = bearer(member);
	}

	@Test
	void emailFlowUsesCurrentAccountAndWithdrawalPurposeAndEndsAllOldSessions() throws Exception {
		var other = account(null, false);
		var login = sessions
				.issue(new EmailLoginCredentialService.ValidatedMember(member.getId(), member.getPasswordHash()), true);
		bearer = "Bearer " + login.accessToken();
		var sent = mvc.perform(post(VERIFY).header(HttpHeaders.AUTHORIZATION, bearer)
				.contentType("application/json")
				.content(mapper.writeValueAsString(Map.of("email", other.getEmail(), "purpose", "PASSWORD_RESET"))))
				.andExpect(status().isAccepted())
				.andReturn();
		assertTrue(worker.runOnce());
		mvc.perform(get(sent.getResponse().getHeader("Location")))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.status").value("SENT"));
		verify(sender).sendVerificationCode(member.getEmail(), "123456", VerificationPurpose.ACCOUNT_WITHDRAWAL);
		var confirmed = mvc.perform(post(VERIFY + "/code").header(HttpHeaders.AUTHORIZATION, bearer)
				.contentType("application/json")
				.content("{\"code\":\"123456\"}"))
				.andExpect(status().isOk())
				.andReturn();
		assertTrue(sessions.authenticate(login.accessToken()).isPresent());
		String proof =
				mapper.readTree(confirmed.getResponse().getContentAsString()).path("verificationToken").asString();
		var result = withdraw(proof);
		assertEquals(204, result.getResponse().getStatus(), result.getResponse().getContentAsString());
		assertEquals("", result.getResponse().getContentAsString());
		assertEquals("no-store", result.getResponse().getHeader("Cache-Control"));
		assertEquals(2,
				result.getResponse().getHeaders("Set-Cookie").stream().filter(c -> c.contains("Max-Age=0")).count());
		assertTrue(sessions.authenticate(login.accessToken()).isEmpty());
		assertThrows(com.bareum.server.domain.auth.exception.AuthException.class,
				() -> renewals.renew(login.refreshToken()));
		var withdrawn = members.findById(member.getId()).orElseThrow();
		assertTrue(withdrawn.isWithdrawalCompleted());
		assertNotEquals(member.getEmail(), withdrawn.getEmail());
		assertNull(withdrawn.getPasswordHash());
		assertTrue(members.existsById(other.getId()));
		assertTrue(erasures.purge(member.getId()));
		assertFalse(members.existsById(member.getId()));
		assertFalse(erasures.purge(member.getId()));
	}

	@ParameterizedTest
	@ValueSource(strings = {"SIGNUP", "PASSWORD_RESET"})
	void otherPurposesCannotAuthorizeWithdrawal(String purpose) throws Exception {
		problem(withdraw(proof(member, VerificationPurpose.valueOf(purpose))), 400, "AUTH-0007");
		assertActive();
	}

	@Test
	void rejectsAnotherMembersProofExpiredProofAndConsumedProof() throws Exception {
		problem(withdraw(proof(account(null, false), VerificationPurpose.ACCOUNT_WITHDRAWAL)), 400, "AUTH-0007");
		String proof = proof(member, VerificationPurpose.ACCOUNT_WITHDRAWAL);
		jdbc.update("update email_verification set verification_expires_at=? where email=?", Timestamp.from(NOW),
				member.getEmail());
		problem(withdraw(proof), 400, "AUTH-0013");
		proof = proof(member, VerificationPurpose.ACCOUNT_WITHDRAWAL);
		jdbc.update("update email_verification set consumed_at=? where email=?", Timestamp.from(NOW),
				member.getEmail());
		problem(withdraw(proof), 400, "AUTH-0007");
		assertActive();
	}

	@Test
	void blocksWithdrawalPurposeOnAllPublicVerificationRoutes() throws Exception {
		for (String suffix : List.of("", "/resend", "/code")) {
			mvc.perform(post("/api/v1/auth/email-verification" + suffix).contentType("application/json")
					.content("{\"email\":\"" + member.getEmail()
							+ "\",\"purpose\":\"ACCOUNT_WITHDRAWAL\",\"code\":\"123456\"}"))
					.andExpect(status().isForbidden())
					.andExpect(jsonPath("$.code").value("AUTH-0018"));
		}
		assertEquals(0, count("email_verification", "email", member.getEmail()));
	}

	@Test
	void wrongCodesRemainCountedAcrossOuterTransactionAndResendInvalidatesOldCode() throws Exception {
		mvc.perform(post(VERIFY).header(HttpHeaders.AUTHORIZATION, bearer)).andExpect(status().isAccepted());
		assertTrue(worker.runOnce());
		for (int i = 0; i < 5; i++)
			mvc.perform(post(VERIFY + "/code").header(HttpHeaders.AUTHORIZATION, bearer)
					.contentType("application/json")
					.content("{\"code\":\"999999\"}")).andExpect(status().isBadRequest());
		assertEquals(5, jdbc.queryForObject("select attempt_count from email_verification where email=?", Integer.class,
				member.getEmail()));
		mvc.perform(post(VERIFY + "/code").header(HttpHeaders.AUTHORIZATION, bearer)
				.contentType("application/json")
				.content("{\"code\":\"123456\"}")).andExpect(status().isTooManyRequests());
		when(clock.instant()).thenReturn(NOW.plusSeconds(901));
		bearer = bearer(member);
		mvc.perform(post(VERIFY + "/resend").header(HttpHeaders.AUTHORIZATION, bearer))
				.andExpect(status().isAccepted());
		assertTrue(worker.runOnce());
		mvc.perform(post(VERIFY + "/code").header(HttpHeaders.AUTHORIZATION, bearer)
				.contentType("application/json")
				.content("{\"code\":\"123456\"}")).andExpect(status().isBadRequest());
		mvc.perform(post(VERIFY + "/code").header(HttpHeaders.AUTHORIZATION, bearer)
				.contentType("application/json")
				.content("{\"code\":\"654321\"}")).andExpect(status().isOk());
	}

	@ParameterizedTest
	@ValueSource(strings = {"UPLOAD", "PARSE", "PENDING", "PROCESSING", "REPORT_GENERATION"})
	void ongoingWorkRejectsWithdrawalWithoutConsumingProof(String kind) throws Exception {
		long report = upload(member);
		if (kind.equals("UPLOAD"))
			intake(member, true);
		else if (kind.equals("PARSE"))
			jdbc.update("insert into report_parse_attempt(report_id,process_status) values (?,'PROCESSING')", report);
		else {
			long analysis = analysis(report, kind.equals("REPORT_GENERATION") ? "REPORT_GENERATION_FAILED" : kind);
			if (kind.equals("REPORT_GENERATION"))
				jdbc.update(
						"insert into report_analysis_step(report_analysis_id,step_code,status) values (?,'REPORT_GENERATION','PROCESSING')",
						analysis);
		}
		String proof = proof(member, VerificationPurpose.ACCOUNT_WITHDRAWAL);
		problem(withdraw(proof), 409, "MEMBER-0002");
		assertNull(jdbc.queryForObject("select consumed_at from email_verification where email=?", Timestamp.class,
				member.getEmail()));
		assertActive();
		assertEquals(1, count("report_content", "report_id", report));
	}

	@Test
	void storageFailureKeepsCleanupPendingAndOldCleanupCannotDeleteRejoinedAccount() throws Exception {
		long report = upload(member);
		long attempt = jdbc.queryForObject(
				"""
						insert into report_parse_attempt(report_id, process_status, produced_content_id, extraction_quality, started_at, completed_at)
						select report_id, 'SUCCEEDED', id, 'COMPLETE', ?, ? from report_content where report_id=?
						returning id
						""",
				Long.class, Timestamp.from(NOW.minusSeconds(1)), Timestamp.from(NOW), report);
		long intake = jdbc.queryForObject(
				"""
						insert into report_intake_request(member_id, request_key, request_fingerprint, status, requested_at,
						    processing_deadline_at, report_id, parse_attempt_id, response_status, response_body, completed_at, expires_at)
						values (?, ?, ?, 'SUCCEEDED', ?, ?, ?, ?, 201, '{}', ?, ?) returning id
						""",
				Long.class, member.getId(), UUID.randomUUID(), "a".repeat(64),
				Timestamp.from(NOW.minusSeconds(2)), Timestamp.from(NOW.plusSeconds(300)), report, attempt,
				Timestamp.from(NOW), Timestamp.from(NOW.plusSeconds(86400)));
		long analysis = analysis(report, "SUCCEEDED");
		addResults(analysis);
		String key = jdbc.queryForObject("select object_key from report_file where report_id=?", String.class, report);
		doThrow(new IllegalStateException("test-only-storage-failure")).doNothing()
				.when(store)
				.delete(key, "version-1");
		assertEquals(204, withdraw(proof(member, VerificationPurpose.ACCOUNT_WITHDRAWAL)).getResponse().getStatus());
		assertEquals(0, count("report_intake_request", "id", intake));
		assertEquals(0, count("report_parse_attempt", "id", attempt));
		assertEquals(0, count("report_content", "report_id", report));
		assertEquals(0, count("report_analysis", "id", analysis));
		assertEquals("deleted",
				jdbc.queryForObject("select filename from report_file where report_id=?", String.class, report));
		assertEquals(0, count("issue_group", "report_analysis_id", analysis));
		var rejoined = account(member.getEmail(), false);
		long newReport = upload(rejoined);
		String newProof = proof(rejoined, VerificationPurpose.SIGNUP);
		assertNotNull(newProof);
		maintenance.deleteSources();
		assertFalse(erasures.purge(member.getId()));
		assertEquals(1, count("member_erasure", "member_id", member.getId()));
		maintenance.deleteSources();
		assertTrue(erasures.purge(member.getId()));
		assertFalse(members.existsById(member.getId()));
		assertEquals(0, count("report_file", "report_id", report));
		assertEquals(0, count("report", "id", report));
		assertTrue(members.existsById(rejoined.getId()));
		assertEquals(1, count("report", "id", newReport));
		assertEquals(1, count("email_verification", "email", rejoined.getEmail()));
		assertTrue(sessions.authenticate(bearer(rejoined).substring(7)).isPresent());
		verify(store, times(2)).delete(key, "version-1");
	}

	@Test
	void orphanUploadWaitsForExistingSafetyDelayAndIsEventuallyErased() throws Exception {
		long id = intake(member, false);
		assertEquals(204, withdraw(proof(member, VerificationPurpose.ACCOUNT_WITHDRAWAL)).getResponse().getStatus());
		assertFalse(erasures.purge(member.getId()));
		maintenance.deleteSources();
		verifyNoInteractions(store);
		when(clock.instant()).thenReturn(NOW.plusSeconds(3601));
		when(store.findVersions(anyString())).thenReturn(List.of("orphan-version"));
		maintenance.deleteSources();
		assertTrue(erasures.purge(member.getId()));
		assertEquals(0, count("report_intake_request", "id", id));
	}

	@Test
	void rollbackRestoresProofIdentityAndSessionWhenDatabaseCleanupFails() throws Exception {
		String proof = proof(member, VerificationPurpose.ACCOUNT_WITHDRAWAL);
		doThrow(new IllegalStateException("test-only-db-failure"))
				.when((MemberWithdrawalDataRepository)AopTestUtils.getUltimateTargetObject(data))
				.scheduleFiles(eq(member.getId()), any());
		assertEquals(500, withdraw(proof).getResponse().getStatus());
		assertActive();
		assertEquals(member.getEmail(), members.findById(member.getId()).orElseThrow().getEmail());
		assertNull(jdbc.queryForObject("select consumed_at from email_verification where email=?", Timestamp.class,
				member.getEmail()));
		assertEquals(0, count("member_erasure", "member_id", member.getId()));
	}

	@Test
	void googleMustMatchConnectedSubjectAndCanRejoinWithTheSameSubject() throws Exception {
		var owner = account(null, true);
		String subject = UUID.randomUUID().toString();
		subjects.add(subject);
		connections.saveAndFlush(MemberAuth.create(owner, OAuthProvider.GOOGLE, subject, owner.getEmail(), NOW));
		bearer = bearer(owner);
		mvc.perform(post(VERIFY).header(HttpHeaders.AUTHORIZATION, bearer))
				.andExpect(status().isForbidden())
				.andExpect(jsonPath("$.code").value("AUTH-0015"));
		String nonce = issueNonce();
		stubGoogleProof("different", "other", nonce);
		problem(googleWithdraw("different"), 400, "MEMBER-0003");
		assertTrue(members.existsByEmailIgnoreCase(owner.getEmail()));
		stubGoogleProof("same", subject, nonce);
		assertEquals(204, googleWithdraw("same").getResponse().getStatus());
		assertTrue(connections.findMemberId(OAuthProvider.GOOGLE, subject).isEmpty());
		var rejoined = account(owner.getEmail(), true);
		connections.saveAndFlush(MemberAuth.create(rejoined, OAuthProvider.GOOGLE, subject, rejoined.getEmail(), NOW));
		assertEquals(0, count("google_withdrawal_nonce", "member_id", owner.getId()));
		assertTrue(erasures.purge(owner.getId()));
		assertEquals(rejoined.getId(), connections.findMemberId(OAuthProvider.GOOGLE, subject).orElseThrow());
		problem(googleWithdraw("same"), 401, "AUTH-0017");
		bearer = bearer(rejoined);
		issueNonce();
		problem(googleWithdraw("same"), 400, "MEMBER-0003");
	}

	@Test
	void googleCredentialCannotWithdrawLocalAccountAndMissingOrDoubleProofIsRejected() throws Exception {
		problem(mvc.perform(post(NONCE).header(HttpHeaders.AUTHORIZATION, bearer)).andReturn(), 400, "MEMBER-0003");
		stubGoogleProof("google", "subject", tokens.generate());
		problem(googleWithdraw("google"), 400, "MEMBER-0003");
		for (String body : List.of("{}",
				"{\"idToken\":\"google\",\"verificationToken\":\"" + tokens.generate() + "\"}"))
			problem(mvc.perform(delete(PATH).header(HttpHeaders.AUTHORIZATION, bearer)
					.contentType("application/json")
					.content(body)).andReturn(), 400, "MEMBER-0003");
		assertActive();
	}

	@Test
	void googleWithdrawalRetriesWithSameCredentialOnceWorkEndsWithinValidity() throws Exception {
		var owner = account(null, true);
		String subject = UUID.randomUUID().toString();
		connections.saveAndFlush(MemberAuth.create(owner, OAuthProvider.GOOGLE, subject, owner.getEmail(), NOW));
		bearer = bearer(owner);
		stubGoogleProof("retry", subject, issueNonce());
		long running = analysis(upload(owner), "PROCESSING");
		problem(googleWithdraw("retry"), 409, "MEMBER-0002");
		assertTrue(sessions.authenticate(bearer.substring(7)).isPresent());
		jdbc.update("update report_analysis set status='SUCCEEDED' where id=?", running);
		when(clock.instant()).thenReturn(NOW.plusSeconds(299));
		assertEquals(204, googleWithdraw("retry").getResponse().getStatus());
		assertEquals(0, count("google_withdrawal_nonce", "member_id", owner.getId()));
	}

	@Test
	void invalidGoogleProofKeepsLoginAndVerificationOutageKeepsItsStatus() throws Exception {
		when(google.verifyForWithdrawal("invalid"))
				.thenThrow(new AuthException(AuthErrorCode.INVALID_GOOGLE_AUTHENTICATION));
		when(google.verifyForWithdrawal("unavailable"))
				.thenThrow(new AuthException(AuthErrorCode.GOOGLE_AUTHENTICATION_UNAVAILABLE));
		problem(googleWithdraw("invalid"), 400, "MEMBER-0003");
		problem(googleWithdraw("unavailable"), 503, "AUTH-0026");
		assertActive();
	}

	@Test
	void replacedAndExpiredWithdrawalNoncesRequireNewGoogleAuthentication() throws Exception {
		var owner = account(null, true);
		String subject = UUID.randomUUID().toString();
		connections.saveAndFlush(MemberAuth.create(owner, OAuthProvider.GOOGLE, subject, owner.getEmail(), NOW));
		bearer = bearer(owner);
		stubGoogleProof("old", subject, issueNonce());
		String latest = issueNonce();
		stubGoogleProof("latest", subject, latest);
		problem(googleWithdraw("old"), 400, "MEMBER-0003");
		assertEquals(tokens.hash(latest), jdbc.queryForObject(
				"select nonce_hash from google_withdrawal_nonce where member_id=?", String.class, owner.getId()));
		when(clock.instant()).thenReturn(NOW.plusSeconds(300));
		problem(googleWithdraw("latest"), 400, "MEMBER-0003");
		assertTrue(sessions.authenticate(bearer.substring(7)).isPresent());
		stubGoogleProof("fresh", subject, issueNonce());
		assertEquals(204, googleWithdraw("fresh").getResponse().getStatus());
	}

	private void stubGoogleProof(String token, String subject, String nonce) {
		when(google.verifyForWithdrawal(token)).thenReturn(new GoogleIdTokenVerifier.WithdrawalProof(subject, nonce));
	}

	private String issueNonce() throws Exception {
		var result = mvc.perform(post(NONCE).header(HttpHeaders.AUTHORIZATION, bearer))
				.andExpect(status().isOk())
				.andExpect(header().string("Cache-Control", "no-store"))
				.andExpect(jsonPath("$.expiresIn").value(300))
				.andReturn();
		return mapper.readTree(result.getResponse().getContentAsByteArray()).path("nonce").asString();
	}

	@Test
	void twoConcurrentWithdrawalsCommitOnlyOnce() throws Exception {
		String proof = proof(member, VerificationPurpose.ACCOUNT_WITHDRAWAL);
		try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
			var start = new CountDownLatch(1);
			Callable<Integer> request = () -> {
				start.await();
				return withdraw(proof).getResponse().getStatus();
			};
			var a = executor.submit(request);
			var b = executor.submit(request);
			start.countDown();
			var statuses = List.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS));
			assertEquals(1, statuses.stream().filter(s -> s == 204).count(), statuses.toString());
			assertTrue(statuses.stream().allMatch(s -> s == 204 || s == 401), statuses.toString());
		}
		assertEquals(1, count("member_erasure", "member_id", member.getId()));
	}

	@Test
	void apiRequiresAuthenticationAndDocumentsWithdrawalEndpoints() throws Exception {
		mvc.perform(delete(PATH).contentType("application/json").content("{}")).andExpect(status().isForbidden());
		mvc.perform(post(NONCE)).andExpect(status().isForbidden());
		mvc.perform(post(VERIFY)).andExpect(status().isForbidden());
		var spec = mvc.perform(get("/v3/api-docs")).andExpect(status().isOk()).andReturn();
		var paths = mapper.readTree(spec.getResponse().getContentAsString()).path("paths");
		assertTrue(paths.path(PATH).has("delete"));
		assertResponses(paths.path(NONCE).path("post").path("responses"), "200", "400", "401", "403");
		assertResponses(paths.path(VERIFY).path("post").path("responses"), "202", "401", "403", "429", "503");
		assertResponses(paths.path(VERIFY + "/resend").path("post").path("responses"), "202", "400", "401", "403",
				"429", "500", "503");
		assertResponses(paths.path(VERIFY + "/code").path("post").path("responses"), "200", "400", "401", "403", "409",
				"429");
	}

	private void assertResponses(tools.jackson.databind.JsonNode responses, String... codes) {
		for (String code : codes)
			assertTrue(responses.has(code), () -> "Missing OpenAPI response " + code);
	}

	private MvcResult withdraw(String proof) throws Exception {
		return mvc.perform(delete(PATH).header(HttpHeaders.AUTHORIZATION, bearer)
				.contentType("application/json")
				.content(mapper.writeValueAsString(Map.of("verificationToken", proof)))).andReturn();
	}

	private MvcResult googleWithdraw(String token) throws Exception {
		return mvc.perform(delete(PATH).header(HttpHeaders.AUTHORIZATION, bearer)
				.contentType("application/json")
				.content(mapper.writeValueAsString(Map.of("idToken", token)))).andReturn();
	}

	private void problem(MvcResult result, int status, String code) {
		assertEquals(status, result.getResponse().getStatus());
		assertEquals(code, mapper.readTree(result.getResponse().getContentAsByteArray()).path("code").asString());
	}

	private void assertActive() {
		assertFalse(members.findById(member.getId()).orElseThrow().isWithdrawalCompleted());
		assertTrue(sessions.authenticate(bearer.substring(7)).isPresent());
	}

	private Member account(String email, boolean googleAccount) {
		if (email == null)
			email = UUID.randomUUID() + "@example.invalid";
		var created = members.saveAndFlush(googleAccount ? Member.createGoogle(email, "tester")
				: Member.createLocal(email, "tester", "test-hash"));
		jdbc.update("update member set created_at=? where id=?", Timestamp.from(NOW.minusSeconds(60)), created.getId());
		var result = members.findById(created.getId()).orElseThrow();
		accounts.add(result);
		return result;
	}

	private String bearer(Member account) {
		Instant now = clock.instant();
		return "Bearer " + jwt.issue("access", account.getId(), UUID.randomUUID(), now, now.plusSeconds(900),
				account.getPasswordVersion());
	}

	private String proof(Member account, VerificationPurpose purpose) {
		String raw = tokens.generate();
		var verification =
				EmailVerification.request(account.getEmail(), purpose, "test-code-hash", NOW.plusSeconds(300));
		verification.markSent(NOW, 300);
		verification.markVerified(tokens.hash(raw), NOW, NOW.plusSeconds(600));
		verifications.saveAndFlush(verification);
		return raw;
	}

	private long upload(Member account) {
		long id = jdbc.queryForObject("insert into report(member_id,report_type) values (?,'PLAN') returning id",
				Long.class, account.getId());
		jdbc.update("insert into report_content(report_id,content) values (?,'{}')", id);
		jdbc.update(
				"insert into report_file(report_id,file_role,file_format,filename,size_bytes,object_key,version_id) values (?,'ORIGINAL','PDF','private.pdf',1,?,'version-1')",
				id, "reports/" + account.getId() + "/" + UUID.randomUUID());
		return id;
	}

	private long analysis(long report, String status) {
		return jdbc.queryForObject(
				"insert into report_analysis(content_id,request_key,ruleset_version,prompt_version,status) select id,?,'rules','prompt',? from report_content where report_id=? returning id",
				Long.class, UUID.randomUUID(), status, report);
	}

	private void addResults(long analysis) {
		jdbc.update(
				"insert into analysis_result_report(report_analysis_id,generated_at,summary) values (?,now(),'private summary')",
				analysis);
		jdbc.update(
				"insert into report_analysis_step(report_analysis_id,step_code,status) values (?,'REPORT_GENERATION','SUCCEEDED')",
				analysis);
		long area = jdbc.queryForObject(
				"insert into report_analysis_area_result(report_analysis_id,area_code) values (?,'EXPRESSION') returning id",
				Long.class, analysis);
		long group = jdbc.queryForObject(
				"insert into issue_group(report_analysis_id,scope) values (?,'DOCUMENT') returning id", Long.class,
				analysis);
		long issue = jdbc.queryForObject(
				"insert into issue(analysis_area_result_id,issue_group_id,severity,title,reason) values (?,?,'HIGH','private title','private reason') returning id",
				Long.class, area, group);
		jdbc.update(
				"insert into issue_evidence(issue_id,evidence_type,source_title,quoted_text) values (?,'LAW','private','private')",
				issue);
		jdbc.update("insert into issue_suggestion(issue_group_id,changes,generation_type) values (?,'[]','RULE')",
				group);
		jdbc.update("insert into analysis_progress_event(analysis_id,event_id) values (?,?)", analysis,
				UUID.randomUUID());
		jdbc.update("insert into analysis_request(request_key,analysis_id) values (?,?)", UUID.randomUUID(), analysis);
	}

	private long intake(Member account, boolean active) {
		return jdbc.queryForObject(
				"""
						insert into report_intake_request(member_id,request_key,request_fingerprint,status,requested_at,
						    processing_deadline_at,source_object_key,reserved_filename,response_status,response_body,completed_at,expires_at,source_cleanup_after)
						values (?,?,?, ?,?,?,?, 'private.pdf', ?,cast(? as jsonb),?,?,?) returning id
						""",
				Long.class, account.getId(), UUID.randomUUID(), "a".repeat(64), active ? "PROCESSING" : "FAILED",
				Timestamp.from(NOW), Timestamp.from(NOW.plusSeconds(300)),
				"reports/" + account.getId() + "/orphan-" + UUID.randomUUID(),
				active ? null : 500, active ? null : "{}", active ? null : Timestamp.from(NOW),
				active ? null : Timestamp.from(NOW.plusSeconds(86400)),
				active ? null : Timestamp.from(NOW.plusSeconds(3600)));
	}

	private int count(String table, String column, Object value) {
		return jdbc.queryForObject("select count(*) from " + table + " where " + column + "=?", Integer.class, value);
	}

	@AfterEach
	void cleanup() {
		reset((MemberWithdrawalDataRepository)AopTestUtils.getUltimateTargetObject(data));
		for (var account : accounts) {
			long id = account.getId();
			String reports = "select id from report where member_id=?";
			String bodies = "select id from report_content where report_id in(" + reports + ")";
			String analyses = "select id from report_analysis where content_id in(" + bodies + ")";
			jdbc.update("delete from report_intake_request where member_id=?", id);
			for (String table : List.of("issue_group", "report_analysis_area_result", "analysis_result_report",
					"report_analysis_step"))
				jdbc.update("delete from " + table + " where report_analysis_id in(" + analyses + ")", id);
			jdbc.update("delete from report_analysis where content_id in(" + bodies + ")", id);
			jdbc.update("delete from report_parse_attempt where report_id in(" + reports + ")", id);
			jdbc.update("delete from report_content where report_id in(" + reports + ")", id);
			jdbc.update("delete from report_file where report_id in(" + reports + ")", id);
			jdbc.update("delete from report where member_id=?", id);
			for (String table : List.of("email_verification_send_log", "email_verification_outbox",
					"email_verification"))
				jdbc.update("delete from " + table + " where email=?", account.getEmail());
			for (String table : List.of("refresh_token", "revoked_login_session", "member_auth", "member_term"))
				jdbc.update("delete from " + table + " where member_id=?", id);
			jdbc.update("delete from member where id=?", id);
		}
		for (String subject : subjects)
			jdbc.update("delete from google_signup_proof where google_subject=?", subject);
		accounts.clear();
		subjects.clear();
	}

	@Test
	void uploadWaitingForWithdrawalCommitCannotStartForTheOldMember() throws Exception {
		String proof = proof(member, VerificationPurpose.ACCOUNT_WITHDRAWAL);
		var insideWithdrawal = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		doAnswer(invocation -> {
			insideWithdrawal.countDown();
			if (!release.await(10, TimeUnit.SECONDS))
				throw new IllegalStateException("test timeout");
			return invocation.callRealMethod();
		}).when((MemberWithdrawalDataRepository)AopTestUtils.getUltimateTargetObject(data))
				.scheduleFiles(eq(member.getId()), any());
		try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
			var withdrawal = executor.submit(() -> withdraw(proof).getResponse().getStatus());
			assertTrue(insideWithdrawal.await(10, TimeUnit.SECONDS));
			var upload = executor.submit(() -> {
				try {
					intakes.reserve(member.getId(), UUID.randomUUID(), "a".repeat(64),
							"reports/" + member.getId() + "/concurrent", "concurrent.pdf");
					return false;
				} catch (com.bareum.server.domain.auth.exception.AuthException rejected) {
					return rejected
							.getBaseErrorCode() == com.bareum.server.domain.auth.exception.AuthErrorCode.INVALID_ACCESS_TOKEN;
				}
			});
			release.countDown();
			assertEquals(204, withdrawal.get(20, TimeUnit.SECONDS));
			assertTrue(upload.get(20, TimeUnit.SECONDS));
		} finally {
			release.countDown();
		}
		assertEquals(0, count("report_intake_request", "member_id", member.getId()));
	}
}
