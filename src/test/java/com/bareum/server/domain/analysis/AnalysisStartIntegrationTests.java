package com.bareum.server.domain.analysis;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import com.bareum.server.domain.analysis.config.AnalysisExecutionVersions;
import com.bareum.server.domain.analysis.enums.AnalysisStepCode;
import com.bareum.server.domain.analysis.exception.AnalysisException;
import com.bareum.server.domain.analysis.repository.AnalysisDispatchRepository;
import com.bareum.server.domain.analysis.repository.ReportAnalysisStepRepository;
import com.bareum.server.domain.auth.service.EmailLoginCredentialService.ValidatedMember;
import com.bareum.server.domain.auth.service.LoginSessionService;
import com.bareum.server.domain.member.entity.Member;
import com.bareum.server.domain.member.repository.MemberRepository;

import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
	properties = {"analysis.ruleset-version=test-rules", "analysis.prompt-version=test-prompt"})
class AnalysisStartIntegrationTests {
	@LocalServerPort
	private int port;
	@Autowired
	private JdbcTemplate jdbc;
	@Autowired
	private MemberRepository members;
	@Autowired
	private LoginSessionService sessions;
	@MockitoSpyBean
	private ReportAnalysisStepRepository steps;
	@MockitoSpyBean
	private AnalysisDispatchRepository dispatches;
	private final HttpClient http = HttpClient.newHttpClient();
	private final JsonMapper json = JsonMapper.builder().build();
	private final List<Long> memberIds = new ArrayList<>();

	@Test
	void storesAllPendingStepsAndPinnedInputAndReplaysEvenAfterCompletion() throws Exception {
		var owner = account();
		long report = readyReport(owner);
		var key = UUID.randomUUID();
		long id = acceptedId(post(owner, report, key));
		assertEquals(List.of("test-rules", "test-prompt", "PENDING"), jdbc.queryForObject("""
				select a.ruleset_version, a.prompt_version, a.status from report_analysis a
				join report_content c on c.id=a.content_id where a.id=? and c.report_id=?
				""", (rs, row) -> List.of(rs.getString(1), rs.getString(2), rs.getString(3)), id, report));
		assertEquals(Set.of("STRUCTURE", "REGULATION", "EXPRESSION", "CONSISTENCY", "SUGGESTION", "SCORING",
				"REPORT_GENERATION"), Set.copyOf(jdbc.queryForList("""
						select step_code from report_analysis_step where report_analysis_id=? and status='PENDING'
						""", String.class, id)));
		assertEquals(id, acceptedId(post(owner, report, key)));
		assertEquals(List.of("SUBMIT"), jdbc.queryForList("""
				select next_action from analysis_dispatch where analysis_id=? and next_attempt_at <= now()
				""", String.class, id));
		jdbc.update("update report_analysis set status='SUCCEEDED' where id=?", id);
		assertEquals(id, acceptedId(post(owner, report, key)));
		assertConflict(post(owner, report, UUID.randomUUID()), "ANALYSIS-0019");
		jdbc.update("update report_analysis set deleted_at=now() where id=?", id);
		assertConflict(post(owner, report, key), "ANALYSIS-0016");
		assertNotEquals(id, acceptedId(post(owner, report, UUID.randomUUID())));
	}

	@Test
	void concurrentRetriesShareAnIdAndDifferentReportsCompeteForOneActiveSlot() throws Exception {
		var owner = account();
		long first = readyReport(owner);
		long second = readyReport(owner);
		var key = UUID.randomUUID();
		var a = send(owner.token(), Long.toString(first), key.toString());
		var b = send(owner.token(), Long.toString(first), key.toString());
		long id = acceptedId(a.get(10, TimeUnit.SECONDS));
		assertEquals(id, acceptedId(b.get(10, TimeUnit.SECONDS)));
		assertEquals(1, jdbc.queryForObject("select count(*) from analysis_dispatch where analysis_id=?", Integer.class,
				id));
		assertConflict(post(owner, second, key), "ANALYSIS-0016");
		jdbc.update("update report_analysis set status='PROCESSING' where id=?", id);
		assertConflict(post(owner, second, UUID.randomUUID()), "ANALYSIS-0017");
		jdbc.update("update report_analysis set status='FAILED' where id=?", id);

		var left = send(owner.token(), Long.toString(first), UUID.randomUUID().toString());
		var right = send(owner.token(), Long.toString(second), UUID.randomUUID().toString());
		var responses = List.of(left.get(10, TimeUnit.SECONDS), right.get(10, TimeUnit.SECONDS));
		assertEquals(List.of(202, 409), responses.stream().map(HttpResponse::statusCode).sorted().toList());
		assertConflict(responses.stream().filter(r -> r.statusCode() == 409).findFirst().orElseThrow(),
				"ANALYSIS-0017");
	}

	@Test
	void ownershipAndGlobalKeyCollisionsDoNotDiscloseAnotherAnalysis() throws Exception {
		var alice = account();
		var bob = account();
		long first = readyReport(alice);
		long second = readyReport(bob);
		var key = UUID.randomUUID();
		assertEquals(404, post(bob, first, key).statusCode());
		var a = send(alice.token(), Long.toString(first), key.toString());
		var b = send(bob.token(), Long.toString(second), key.toString());
		var responses = List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS));
		assertEquals(List.of(202, 409), responses.stream().map(HttpResponse::statusCode).sorted().toList());
		var conflict = responses.stream().filter(r -> r.statusCode() == 409).findFirst().orElseThrow();
		assertConflict(conflict, "ANALYSIS-0016");
		assertFalse(json.readTree(conflict.body()).has("analysisId"));
	}

	@Test
	void requiresSuccessfulParseAndLiveViewerPdfAndAcceptsConvertedPdf() throws Exception {
		var owner = account();
		long report = readyReport(owner);
		var key = UUID.randomUUID();
		jdbc.update("update report_parse_attempt set process_status='FAILED' where report_id=?", report);
		assertConflict(post(owner, report, key), "ANALYSIS-0018");
		jdbc.update("update report_parse_attempt set process_status='SUCCEEDED' where report_id=?", report);
		jdbc.update("update report_file set file_format='DOCX' where report_id=?", report);
		assertConflict(post(owner, report, key), "ANALYSIS-0018");
		addPdf(report, "CONVERTED_PDF");
		jdbc.update("update report_file set deleted_at=now() where report_id=? and file_role='CONVERTED_PDF'", report);
		assertConflict(post(owner, report, key), "ANALYSIS-0018");
		jdbc.update("update report_file set deleted_at=null where report_id=?", report);
		acceptedId(post(owner, report, key));
	}

	@Test
	void sourceCancellationAndStartCannotBothSucceed() throws Exception {
		var owner = account();
		long report = readyReport(owner);
		var start = send(owner.token(), Long.toString(report), UUID.randomUUID().toString());
		var cancel = http.sendAsync(HttpRequest.newBuilder(uri("/api/v1/reports/" + report + "/source"))
				.header("Authorization", "Bearer " + owner.token())
				.DELETE()
				.build(), HttpResponse.BodyHandlers.ofString());
		var statuses =
				List.of(start.get(10, TimeUnit.SECONDS).statusCode(), cancel.get(10, TimeUnit.SECONDS).statusCode());
		assertEquals(List.of(202, 409), statuses.stream().sorted().toList());
	}

	@Test
	void failedStepRegistrationRollsBackTheRequestAndAllowsRetry() throws Exception {
		var owner = account();
		long report = readyReport(owner);
		var key = UUID.randomUUID();
		doThrow(new IllegalStateException("step write failed"))
				.when(steps)
				.save(argThat(step -> step.getStepCode() == AnalysisStepCode.SCORING));
		assertEquals(500, post(owner, report, key).statusCode());
		assertEquals(0,
				jdbc.queryForObject("select count(*) from report_analysis where request_key=?", Integer.class, key));
		reset(steps);
		acceptedId(post(owner, report, key));
	}

	@Test
	void failedDispatchRegistrationRollsBackAnalysisAndAllowsTheSameRequestToRetry() throws Exception {
		var owner = account();
		long report = readyReport(owner);
		var key = UUID.randomUUID();
		doThrow(new IllegalStateException("dispatch write failed")).when(dispatches).enqueue(anyLong());
		assertEquals(500, post(owner, report, key).statusCode());
		assertEquals(0,
				jdbc.queryForObject("select count(*) from report_analysis where request_key=?", Integer.class, key));
		reset(dispatches);
		long id = acceptedId(post(owner, report, key));
		assertEquals("SUBMIT",
				jdbc.queryForObject("select next_action from analysis_dispatch where analysis_id=?", String.class, id));
	}

	@ParameterizedTest
	@ValueSource(
		strings = {"/analyses", "/analyses/{analysisId}/retry", "/analyses/{analysisId}/cancel", "/reports/{reportId}"})
	void publishedContractMatchesTheRegistrationEndpoint(String path) throws Exception {
		boolean deleteReport = path.equals("/reports/{reportId}");
		String pointer = path.replace("/", "~1") + (deleteReport ? "/delete" : "/post");
		var contract = json.readTree(Files.readString(Path.of("packages/contracts/analysis/1.0.0/openapi.json")))
				.at("/paths/" + pointer);
		var api = http.send(HttpRequest.newBuilder(uri("/v3/api-docs")).GET().build(),
				HttpResponse.BodyHandlers.ofString());
		assertEquals(200, api.statusCode());
		var operation = json.readTree(api.body()).at("/paths/~1api~1v1" + pointer);
		assertEquals(contract.required("operationId"), operation.required("operationId"));
		assertEquals(contract.has("requestBody"), operation.has("requestBody"));
		for (var expected : contract.required("parameters")) {
			var actual = operation.required("parameters")
					.values()
					.stream()
					.filter(parameter -> parameter.required("name").equals(expected.required("name")))
					.findFirst()
					.orElseThrow();
			assertEquals(expected.required("in"), actual.required("in"));
			assertEquals(expected.required("required"), actual.required("required"));
			assertEquals(expected.at("/schema/format"), actual.at("/schema/format"));
		}
		assertEquals(contract.required("responses").propertyNames(), operation.required("responses").propertyNames());
		if (path.endsWith("/cancel") || deleteReport) {
			assertEquals(1, operation.required("parameters").size());
			assertFalse(operation.required("responses").required("204").has("content"));
			return;
		}
		assertEquals("#/components/schemas/AnalysisStartResponse",
				operation.at("/responses/202/content/application~1json/schema/$ref").asString());
	}

	@Test
	void validatesAuthBodyAndKeyBeforeRegistration() throws Exception {
		var owner = account();
		long report = readyReport(owner);
		assertEquals(401, send(null, Long.toString(report), UUID.randomUUID().toString()).get().statusCode());
		assertEquals(400, send(owner.token(), "0", UUID.randomUUID().toString()).get().statusCode());
		assertEquals(400, send(owner.token(), "null", UUID.randomUUID().toString()).get().statusCode());
		assertEquals(400, send(owner.token(), Long.toString(report), null).get().statusCode());
		assertEquals(400, send(owner.token(), Long.toString(report), "invalid").get().statusCode());
	}

	@ParameterizedTest
	@ValueSource(strings = {"", " "})
	void rejectsUnconfiguredExecutionVersions(String version) {
		assertThrows(AnalysisException.class, () -> new AnalysisExecutionVersions(version, "test").requireConfigured());
		assertThrows(AnalysisException.class, () -> new AnalysisExecutionVersions("test", version).requireConfigured());
	}

	@ParameterizedTest
	@ValueSource(strings = {"FAILED", "PARTIAL_FAILED"})
	void retryStartsAllChecksFromFrozenInputAndReplaysAfterCompletion(String failure) throws Exception {
		var owner = account();
		long report = readyReport(owner);
		var startKey = UUID.randomUUID();
		long source = acceptedId(post(owner, report, startKey));
		markFailed(source, failure);
		assertConflict(retry(owner, source, startKey), "ANALYSIS-0016");

		var key = UUID.randomUUID();
		var first = sendRetry(owner.token(), source, key.toString());
		var second = sendRetry(owner.token(), source, key.toString());
		long result = acceptedId(first.get(10, TimeUnit.SECONDS));
		assertEquals(result, acceptedId(second.get(10, TimeUnit.SECONDS)));
		assertNotEquals(source, result);
		assertEquals(1,
				jdbc.queryForObject(
						"""
								select count(*) from report_analysis old join report_analysis fresh on old.content_id=fresh.content_id
								where old.id=? and fresh.id=? and old.status=? and old.ruleset_version='old'
								  and old.ai_issue_groups is not null and old.failure_code='CHECK_FAILED'
								  and fresh.status='PENDING' and fresh.ruleset_version='test-rules' and fresh.prompt_version='test-prompt'
								""",
						Integer.class, source, result, failure));
		assertEquals(7,
				jdbc.queryForObject(
						"select count(*) from report_analysis_step where report_analysis_id=? and status='PENDING'",
						Integer.class, result));
		assertEquals(List.of(result),
				jdbc.queryForList("select analysis_id from analysis_dispatch where analysis_id in (?,?)",
						Long.class, source, result));
		assertConflict(post(owner, report, key), "ANALYSIS-0016");
		assertConflict(retry(owner, result, key), "ANALYSIS-0016");
		assertConflict(retry(owner, source, UUID.randomUUID()), "ANALYSIS-0017");
		jdbc.update("update report_analysis set status='SUCCEEDED' where id=?", result);
		assertEquals(result, acceptedId(retry(owner, source, key)));
		assertConflict(retry(owner, source, UUID.randomUUID()), "ANALYSIS-0019");
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void deletionAndNewExecutionCannotBothSucceed(boolean retrying) throws Exception {
		var owner = account();
		long report = readyReport(owner);
		long failed = acceptedId(post(owner, report, UUID.randomUUID()));
		markFailed(failed, "FAILED");
		var deletion = http.sendAsync(HttpRequest.newBuilder(uri("/api/v1/reports/" + report))
				.header("Authorization", "Bearer " + owner.token())
				.DELETE()
				.build(), HttpResponse.BodyHandlers.ofString());
		var key = UUID.randomUUID().toString();
		var execution =
				retrying ? sendRetry(owner.token(), failed, key) : send(owner.token(), Long.toString(report), key);
		int deleted = deletion.get(10, TimeUnit.SECONDS).statusCode();
		int started = execution.get(10, TimeUnit.SECONDS).statusCode();
		assertTrue((deleted == 204 && started == 404) || (deleted == 409 && started == 202),
				"delete=" + deleted + ", execution=" + started);
		assertEquals(deleted == 204 ? 1 : 0, jdbc.queryForObject(
				"select count(*) from report_file where report_id=? and cleanup_after is not null", Integer.class,
				report));
	}

	@Test
	void retryAndStartShareOneActiveSlot() throws Exception {
		var owner = account();
		long source = acceptedId(post(owner, readyReport(owner), UUID.randomUUID()));
		markFailed(source, "FAILED");
		long other = readyReport(owner);
		var a = sendRetry(owner.token(), source, UUID.randomUUID().toString());
		var b = send(owner.token(), Long.toString(other), UUID.randomUUID().toString());
		var responses = List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS));
		assertEquals(List.of(202, 409), responses.stream().map(HttpResponse::statusCode).sorted().toList());
		assertConflict(responses.stream().filter(r -> r.statusCode() == 409).findFirst().orElseThrow(),
				"ANALYSIS-0017");
	}

	@Test
	void retryRejectsInaccessibleTargetsInvalidArgumentsAndCancelledAnalyses() throws Exception {
		var owner = account();
		long source = acceptedId(post(owner, readyReport(owner), UUID.randomUUID()));
		var key = UUID.randomUUID();
		assertEquals(401, sendRetry(null, source, key.toString()).get().statusCode());
		assertEquals(400, sendRetry(owner.token(), source, null).get().statusCode());
		assertEquals(400, sendRetry(owner.token(), source, "invalid").get().statusCode());
		assertEquals(400, sendRetry(owner.token(), source, "1-1-1-1-1").get().statusCode());
		assertEquals(400, retry(owner, 0, key).statusCode());
		assertEquals(404, retry(owner, Long.MAX_VALUE, key).statusCode());
		assertEquals(404, retry(account(), source, key).statusCode());
		jdbc.update("update report_analysis set status='CANCELLED' where id=?", source);
		assertConflict(retry(owner, source, key), "ANALYSIS-0027");
		jdbc.update("update report_analysis set deleted_at=now() where id=?", source);
		assertEquals(404, retry(owner, source, key).statusCode());
	}

	@Test
	void failedRetryRegistrationPreservesSourceAndDoesNotConsumeKey() throws Exception {
		var owner = account();
		long source = acceptedId(post(owner, readyReport(owner), UUID.randomUUID()));
		markFailed(source, "PARTIAL_FAILED");
		var key = UUID.randomUUID();
		doThrow(new IllegalStateException("dispatch write failed")).when(dispatches).enqueue(anyLong());
		assertEquals(500, retry(owner, source, key).statusCode());
		assertEquals("PARTIAL_FAILED",
				jdbc.queryForObject("select status from report_analysis where id=?", String.class, source));
		assertEquals(0,
				jdbc.queryForObject("select count(*) from analysis_request where request_key=?", Integer.class, key));
		reset(dispatches);
		assertNotEquals(source, acceptedId(retry(owner, source, key)));
	}

	@Test
	void cancellingAnActiveRetryPreservesThePreviousRunAndAllowsAnotherStart() throws Exception {
		var owner = account();
		long report = readyReport(owner);
		long previous = acceptedId(post(owner, report, UUID.randomUUID()));
		markFailed(previous, "PARTIAL_FAILED");
		long active = acceptedId(retry(owner, previous, UUID.randomUUID()));
		jdbc.update("update report_analysis set status='PROCESSING', started_at=now() where id=?", active);
		jdbc.update("""
				update report_analysis_step set status='PROCESSING', started_at=now()+interval '5 seconds'
				where report_analysis_id=? and step_code='STRUCTURE'
				""", active);
		var request = HttpRequest.newBuilder(uri("/api/v1/analyses/" + active + "/cancel"))
				.header("Authorization", "Bearer " + owner.token())
				.POST(HttpRequest.BodyPublishers.noBody())
				.build();
		var a = http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
		var b = http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
		assertEquals(204, a.get(10, TimeUnit.SECONDS).statusCode());
		assertEquals(204, b.get(10, TimeUnit.SECONDS).statusCode());
		assertEquals(1, jdbc.queryForObject("""
				select count(*) from report_analysis a join report_analysis_step s on s.report_analysis_id=a.id
				where a.id=? and a.status='CANCELLED' and a.progress_version=1 and s.step_code='STRUCTURE'
				and s.status='CANCELLED' and s.finished_at >= s.started_at and s.finished_at=a.finished_at
				""", Integer.class, active));
		assertEquals(1, jdbc.queryForObject("""
				select count(*) from report_analysis where id=? and status='PARTIAL_FAILED'
				and ai_issue_groups is not null and failure_code='CHECK_FAILED'
				""", Integer.class, previous));
		assertNotEquals(active, acceptedId(post(owner, report, UUID.randomUUID())));
	}

	private void markFailed(long id, String status) {
		jdbc.update("""
				update report_analysis set status=?, failure_code='CHECK_FAILED', ai_finished_at=now(),
				       ai_issue_groups='[]', ruleset_version='old', prompt_version='old' where id=?
				""", status, id);
		jdbc.update("delete from analysis_dispatch where analysis_id=?", id);
	}

	private HttpResponse<String> retry(Account owner, long source, UUID key) throws Exception {
		return sendRetry(owner.token(), source, key.toString()).get(10, TimeUnit.SECONDS);
	}

	private CompletableFuture<HttpResponse<String>> sendRetry(String token, long source, String key) {
		var request = HttpRequest.newBuilder(uri("/api/v1/analyses/" + source + "/retry"));
		if (token != null) {
			request.header("Authorization", "Bearer " + token);
		}
		if (key != null) {
			request.header("Idempotency-Key", key);
		}
		return http.sendAsync(request.POST(HttpRequest.BodyPublishers.noBody()).build(),
				HttpResponse.BodyHandlers.ofString());
	}

	private record Account(
		long id,
		String token
	) {
	}

	private Account account() {
		var member = members.saveAndFlush(Member.createLocal(UUID.randomUUID() + "@example.invalid", "tester", "hash"));
		memberIds.add(member.getId());
		return new Account(member.getId(),
				sessions.issue(new ValidatedMember(member.getId(), member.getPasswordHash())).accessToken());
	}

	private long readyReport(Account owner) throws Exception {
		long report = jdbc.queryForObject("insert into report(member_id, report_type) values (?, 'PLAN') returning id",
				Long.class, owner.id());
		var body = Files.readString(Path.of("packages/contracts/report-content/1.0.0/examples/pdf.example.json"));
		long content =
				jdbc.queryForObject("insert into report_content(report_id, content) values (?, ?::jsonb) returning id",
						Long.class, report, body);
		jdbc.update(
				"insert into report_parse_attempt(report_id, produced_content_id, process_status, extraction_quality) values (?, ?, 'SUCCEEDED', 'PARTIAL')",
				report, content);
		addPdf(report, "ORIGINAL");
		return report;
	}

	private void addPdf(long report, String role) {
		jdbc.update(
				"insert into report_file(report_id,file_role,file_format,filename,size_bytes,object_key) values (?,?,'PDF','test.pdf',100,?)",
				report, role, UUID.randomUUID().toString());
	}

	private HttpResponse<String> post(Account owner, long report, UUID key) throws Exception {
		return send(owner.token(), Long.toString(report), key.toString()).get(10, TimeUnit.SECONDS);
	}

	private CompletableFuture<HttpResponse<String>> send(String token, String reportId, String key) {
		var request = HttpRequest.newBuilder(uri("/api/v1/analyses")).header("Content-Type", "application/json");
		if (token != null)
			request.header("Authorization", "Bearer " + token);
		if (key != null)
			request.header("Idempotency-Key", key);
		return http.sendAsync(
				request.POST(HttpRequest.BodyPublishers.ofString("{\"reportId\":" + reportId + "}")).build(),
				HttpResponse.BodyHandlers.ofString());
	}

	private URI uri(String path) {
		return URI.create("http://127.0.0.1:" + port + path);
	}

	private long acceptedId(HttpResponse<String> response) {
		assertEquals(202, response.statusCode(), response.body());
		return json.readTree(response.body()).required("analysisId").asLong();
	}

	private void assertConflict(HttpResponse<String> response, String code) {
		assertEquals(409, response.statusCode(), response.body());
		assertEquals(code, json.readTree(response.body()).required("code").asString());
	}

	@AfterEach
	void cleanUp() {
		http.close();
		for (long owner : memberIds) {
			String reports = "select id from report where member_id=?";
			String contents = "select id from report_content where report_id in (" + reports + ")";
			String analyses = "select id from report_analysis where content_id in (" + contents + ")";
			jdbc.update("delete from report_analysis_step where report_analysis_id in (" + analyses + ")", owner);
			jdbc.update("delete from report_analysis where content_id in (" + contents + ")", owner);
			jdbc.update("delete from report_parse_attempt where report_id in (" + reports + ")", owner);
			jdbc.update("delete from report_content where report_id in (" + reports + ")", owner);
			jdbc.update("delete from report_file where report_id in (" + reports + ")", owner);
			jdbc.update("delete from report where member_id=?", owner);
			jdbc.update("delete from refresh_token where member_id=?", owner);
			jdbc.update("delete from member where id=?", owner);
		}
	}
}
