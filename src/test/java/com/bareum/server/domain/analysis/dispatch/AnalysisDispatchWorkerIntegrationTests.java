package com.bareum.server.domain.analysis.dispatch;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import com.bareum.server.domain.analysis.enums.AnalysisAreaCode;
import com.bareum.server.domain.analysis.enums.AnalysisStepCode;
import com.bareum.server.domain.analysis.enums.AnalysisStepStatus;
import com.bareum.server.domain.analysis.exception.AnalysisErrorCode;
import com.bareum.server.domain.analysis.exception.AnalysisException;
import com.bareum.server.domain.analysis.generation.AnalysisReportGenerationJob;
import com.bareum.server.domain.analysis.progress.AnalysisFinishedSnapshot;
import com.bareum.server.domain.analysis.progress.StepProgress;
import com.bareum.server.domain.analysis.repository.AnalysisDispatchRepository;
import com.bareum.server.domain.analysis.service.command.AnalysisFinishedEventService;
import com.bareum.server.domain.analysis.service.command.AnalysisProgressEventService;
import com.bareum.server.domain.analysis.service.command.AnalysisStatusRecoveryService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@SpringBootTest
class AnalysisDispatchWorkerIntegrationTests {
	@Autowired
	private JdbcTemplate jdbc;
	@Autowired
	private AnalysisDispatchRepository jobs;
	@Autowired
	private AnalysisStatusRecoveryService recovery;
	@Autowired
	private AnalysisProgressEventService progressEvents;
	@Autowired
	private AnalysisFinishedEventService finishedEvents;
	@Autowired
	private AnalysisReportGenerationJob reportGeneration;
	@Value("${analysis.dispatch.progress-check-delay}")
	private Duration progressCheckDelay;
	@Autowired
	private JsonMapper json;

	private final Clock clock = mock(Clock.class);
	private Instant now;
	private final HttpClient http = HttpClient.newHttpClient();
	private final List<Call> calls = new CopyOnWriteArrayList<>();
	private final ConcurrentLinkedQueue<HttpHandler> replies = new ConcurrentLinkedQueue<>();
	private final List<Long> analyses = new ArrayList<>();
	private final List<Long> reports = new ArrayList<>();
	private HttpServer server;
	private long member;
	private String content;
	private AnalysisDispatchWorker worker;

	record Call(
		String method,
		String path,
		String authorization,
		String body
	) {
	}

	@BeforeEach
	void start() throws Exception {
		when(clock.instant()).thenAnswer(inv -> now);
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/", exchange -> {
			try (exchange) {
				calls.add(new Call(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
						exchange.getRequestHeaders().getFirst("Authorization"),
						new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
				HttpHandler reply = replies.poll();
				if (reply == null) {
					exchange.sendResponseHeaders(500, -1);
				} else {
					reply.handle(exchange);
				}
			}
		});
		server.start();
		var base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
		var ai = new AnalysisAiClient(http, json, base, "test-token", Duration.ofSeconds(1), clock);
		worker = new AnalysisDispatchWorker(jobs, ai, recovery, clock, Duration.ofSeconds(35), progressCheckDelay);
		member = jdbc.queryForObject(
				"insert into member(email,name,signup_method) values (?, 'test','LOCAL') returning id",
				Long.class, UUID.randomUUID() + "@example.invalid");
		content = Files.readString(Path.of("packages/contracts/report-content/1.0.0/examples/pdf.example.json"));
	}

	@AfterEach
	void stop() {
		server.stop(0);
		http.close();
		for (long id : analyses) {
			jdbc.update("delete from analysis_result_report where report_analysis_id=?", id);
			jdbc.update("delete from report_analysis_area_result where report_analysis_id=?", id);
			jdbc.update("delete from report_analysis_step where report_analysis_id=?", id);
		}
		for (long report : reports) {
			jdbc.update(
					"delete from report_analysis where content_id in (select id from report_content where report_id=?)",
					report);
			jdbc.update("delete from report_content where report_id=?", report);
			jdbc.update("delete from report where id=?", report);
		}
		jdbc.update("delete from member where id=?", member);
	}

	@Test
	void submitsPinnedInputOnceAndSchedulesProgressOnlyAfterAcceptance() throws Exception {
		long id = enqueue();
		reply(202, "");
		assertTrue(worker.runOnce());
		var call = calls.getFirst();
		assertEquals("POST", call.method());
		assertEquals("/internal/v1/analyses", call.path());
		assertEquals("Bearer test-token", call.authorization());
		var body = json.readTree(call.body());
		var contract =
				json.readTree(Files.readString(Path.of("packages/contracts/analysis-dispatch/1.0.0/openapi.json")));
		assertEquals(contract.at("/components/schemas/Submission/required")
				.values()
				.stream()
				.map(node -> node.asString())
				.sorted()
				.toList(), body.propertyNames().stream().sorted().toList());
		assertEquals(id, body.get("analysisId").asLong());
		assertEquals(reports.getFirst().longValue(), body.get("reportId").asLong());
		assertEquals("PLAN", body.get("reportType").asString());
		assertEquals("rules-v1", body.get("rulesetVersion").asString());
		assertEquals("prompt-v1", body.get("promptVersion").asString());
		assertEquals(json.readTree(content), body.get("content"));
		assertAccepted(id, now.plusSeconds(300));
		assertFalse(worker.runOnce());
	}

	@Test
	void lostResponseAfterAiAcceptanceChecksStatusAndDoesNotPostTwice() throws Exception {
		long id = enqueue();
		var release = new CountDownLatch(1);
		replies.add(exchange -> {
			try {
				exchange.sendResponseHeaders(202, 1);
				release.await(5, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		});
		try {
			assertTrue(worker.runOnce());
		} finally {
			release.countDown();
		}
		assertEquals("TIMEOUT", error(id));
		assertEquals(now.plusSeconds(1), due(id));
		assertFalse(worker.runOnce());
		now = due(id);
		status(id, "RUNNING");
		assertTrue(worker.runOnce());
		assertEquals(List.of("POST", "GET"), methods());
		assertEquals("/internal/v1/analyses/" + id + "/status", calls.getLast().path());
		assertAccepted(id, now.plusSeconds(300));
	}

	@Test
	void retriesOnlyAfterExplicitAbsenceAndWorksOnOtherReportsDuringBackoff() throws Exception {
		long id = enqueue();
		replies.add(exchange -> {
			exchange.getResponseHeaders().add("Retry-After", "20");
			send(exchange, 503, "");
		});
		worker.runOnce();
		assertEquals(now.plusSeconds(20), due(id));
		long other = enqueue();
		reply(202, "");
		worker.runOnce();
		assertAccepted(other, now.plusSeconds(300));
		now = due(id);
		missing();
		reply(202, "");
		worker.runOnce();
		assertEquals(List.of("POST", "POST", "GET", "POST"), methods());
		assertEquals(calls.getFirst().body(), calls.getLast().body());
		assertAccepted(id, now.plusSeconds(300));
	}

	@ParameterizedTest
	@CsvSource({"404,{}", "404,{bad", "401,{}", "200,{\"analysisId\":0}", "409,{}"})
	void arbitraryResponsesDoNotAuthorizeAnotherSubmission(int status, String body) throws Exception {
		long id = enqueue();
		reply(504, "");
		worker.runOnce();
		now = due(id);
		reply(status, body);
		worker.runOnce();
		assertEquals("REVIEW_REQUIRED", action(id));
		assertEquals("PENDING", analysisStatus(id));
		assertEquals(List.of("POST", "GET"), methods());
		assertFalse(worker.runOnce());
	}

	@Test
	void unsuccessfulStatusCheckKeepsCheckingWithoutResendingTheReport() throws Exception {
		long id = enqueue();
		reply(200, "{}");
		worker.runOnce();
		now = due(id);
		reply(503, "");
		worker.runOnce();
		assertEquals("CHECK_ACCEPTANCE", action(id));
		assertEquals(now.plusSeconds(2), due(id));
		now = due(id);
		status(id, "QUEUED");
		worker.runOnce();
		assertEquals(List.of("POST", "GET", "GET"), methods());
		assertAccepted(id, now.plusSeconds(300));
	}

	@Test
	void expiredClaimIsProbedAndOldWorkerCannotUndoTheReceipt() throws Exception {
		long id = enqueue();
		var claim = jobs.claim(now, now.plusSeconds(35)).orElseThrow();
		assertFalse(worker.runOnce());
		now = now.plusSeconds(35);
		status(id, "QUEUED");
		worker.runOnce();
		assertEquals(List.of("GET"), methods());
		jobs.retry(claim, now, "TIMEOUT");
		assertTrue(jobs.submission(claim).isEmpty());
		assertAccepted(id, now.plus(progressCheckDelay));
	}

	@Test
	void onlyTheCurrentClaimCanStartAPendingAnalysis() {
		long id = enqueue();
		var expired = jobs.claim(now, now.plusSeconds(35)).orElseThrow();
		now = now.plusSeconds(35);
		var current = jobs.claim(now, now.plusSeconds(35)).orElseThrow();

		jobs.accepted(expired, now, now.plusSeconds(300));
		jobs.retry(expired, now, "TIMEOUT");
		assertEquals("PENDING", analysisStatus(id));
		assertTrue(jobs.submission(current).isPresent());
		assertEquals(now.plusSeconds(35), due(id));
		assertNull(error(id));

		jobs.accepted(current, now, now.plusSeconds(300));
		assertAccepted(id, now.plusSeconds(300));
		assertEquals(now, jdbc.queryForObject("select started_at from report_analysis where id=?",
				(rs, row) -> rs.getTimestamp(1).toInstant(), id));
	}

	@Test
	void failedAnalysisStartRollsBackTheDispatchUpdate() {
		long id = enqueue();
		var claim = jobs.claim(now, now.plusSeconds(35)).orElseThrow();
		assertThrows(NullPointerException.class, () -> jobs.accepted(claim, null, now.plusSeconds(300)));
		assertEquals("PENDING", analysisStatus(id));
		assertEquals("CHECK_ACCEPTANCE", action(id));
		assertTrue(jobs.submission(claim).isPresent());
		assertEquals(now.plusSeconds(35), due(id));
	}

	@Test
	void lastFailedSubmissionGetsOneFinalCheckAndLeavesARecoverableRecord() throws Exception {
		long id = enqueue();
		for (int delay : List.of(1, 2, 4, 4)) {
			if (!calls.isEmpty()) {
				missing();
			}
			reply(503, "");
			assertTrue(worker.runOnce());
			assertEquals(now.plusSeconds(delay), due(id));
			now = due(id);
		}
		missing();
		worker.runOnce();
		assertEquals(4, methods().stream().filter("POST"::equals).count());
		assertEquals(4, methods().stream().filter("GET"::equals).count());
		assertEquals("REVIEW_REQUIRED", action(id));
		assertEquals("SUBMIT_ATTEMPTS_EXHAUSTED", error(id));
		assertFalse(worker.runOnce());
	}

	@Test
	void restoresMissedStepsWithoutAdvancingTheVersionAgainOrConsumingSubmitAttempts() throws Exception {
		long id = enqueue();
		reply(202, "");
		worker.runOnce();
		Instant firstCheck = due(id);
		var start = now;
		progressEvents.receive(id, UUID.randomUUID(),
				new StepProgress(AnalysisStepCode.STRUCTURE, AnalysisStepStatus.PROCESSING, start, null, null, null));
		assertTrue(due(id).isAfter(firstCheck));
		now = firstCheck;
		assertFalse(worker.runOnce());

		var running = json.createObjectNode().put("analysisId", id).put("status", "RUNNING");
		var steps = running.putArray("steps");
		steps.addObject()
				.put("stepCode", "STRUCTURE")
				.put("status", "SUCCEEDED")
				.put("startedAt", start.toString())
				.put("finishedAt", start.plusSeconds(1).toString());
		steps.addObject()
				.put("stepCode", "REGULATION")
				.put("status", "PROCESSING")
				.put("startedAt", start.plusSeconds(2).toString());
		int before = version(id);
		for (int i = 0; i < 6; i++) {
			now = due(id);
			reply(200, running.toString());
			assertTrue(worker.runOnce());
			assertAccepted(id, now.plus(progressCheckDelay));
			assertEquals(before + 1, version(id));
		}
		assertEquals("SUCCEEDED", stepStatus(id, "STRUCTURE"));
		assertEquals("PROCESSING", stepStatus(id, "REGULATION"));
		assertEquals("PENDING", stepStatus(id, "EXPRESSION"));
		assertEquals(1, jdbc.queryForObject("select attempt_count from analysis_dispatch where analysis_id=?",
				Integer.class, id));
		assertEquals(1, methods().stream().filter("POST"::equals).count());
	}

	@Test
	void transientProgressErrorsRetryOnlyGetAndConfirmedAbsenceRequiresReview() throws Exception {
		long id = enqueue();
		reply(202, "");
		worker.runOnce();
		now = due(id);
		replies.add(exchange -> {
			exchange.getResponseHeaders().add("Retry-After", "600");
			send(exchange, 503, "");
		});
		worker.runOnce();
		assertEquals(now.plusSeconds(600), due(id));
		assertEquals("CHECK_PROGRESS", action(id));
		now = due(id);
		reply(504, "");
		worker.runOnce();
		assertEquals(now.plus(progressCheckDelay), due(id));
		now = due(id);
		missing();
		worker.runOnce();
		assertEquals("ACCEPTED_ANALYSIS_NOT_FOUND", error(id));
		assertEquals("REVIEW_REQUIRED", action(id));
		assertEquals("PROCESSING", analysisStatus(id));
		assertFalse(worker.runOnce());
		assertEquals(List.of("POST", "GET", "GET", "GET"), methods());
	}

	@ParameterizedTest
	@CsvSource({"SUCCEEDED,202", "SUCCEEDED,503", "PARTIAL_FAILED,202", "FAILED,202", "CANCELLED,202"})
	void recoversFinalSnapshotAndIgnoresALaterDuplicateCallback(String status, int receipt) throws Exception {
		long id = enqueue();
		reply(receipt, "");
		worker.runOnce();
		now = due(id);
		var snapshot = finished(id, status);
		if (status.equals("PARTIAL_FAILED")) {
			((ObjectNode)snapshot.path("result")).putObject("validationCoverage")
					.put("totalChecks", 10)
					.put("evaluatedChecks", 8)
					.put("undeterminedChecks", 2);
		}
		reply(200, snapshot.toString());
		assertTrue(worker.runOnce());
		assertFalse(worker.runOnce());
		assertEquals(List.of("POST", "GET"), methods());
		assertEquals(0, jdbc.queryForObject("select count(*) from analysis_progress_event where analysis_id=?",
				Integer.class, id));
		assertEquals(0,
				jdbc.queryForObject("select count(*) from analysis_dispatch where analysis_id=?", Integer.class, id));
		int after = version(id);
		finishedEvents.receive(id, UUID.randomUUID(), json.treeToValue(snapshot, AnalysisFinishedSnapshot.class));
		assertEquals(after, version(id));
		if (status.equals("SUCCEEDED")) {
			assertEquals("PROCESSING", stepStatus(id, "REPORT_GENERATION"));
			assertEquals(4, jdbc.queryForObject(
					"select count(*) from report_analysis_area_result where report_analysis_id=?", Integer.class, id));
			assertEquals(90,
					jdbc.queryForObject("select total_score from report_analysis where id=?", Integer.class, id));
			reportGeneration.generateNext();
			reportGeneration.generateNext();
			assertEquals(1, jdbc.queryForObject(
					"select count(*) from analysis_result_report where report_analysis_id=?", Integer.class, id));
		} else {
			assertEquals(status.equals("CANCELLED") ? "CANCELLED" : "SKIPPED", stepStatus(id, "REPORT_GENERATION"));
			if (status.equals("PARTIAL_FAILED")) {
				assertEquals(1, jdbc.queryForObject("""
						select count(*) from report_analysis where id=? and total_checks=10
						    and evaluated_checks=8 and undetermined_checks=2
						""", Integer.class, id));
				assertEquals("AI_FAILED",
						jdbc.queryForObject("select failure_code from report_analysis where id=?", String.class, id));
				assertEquals(1,
						jdbc.queryForObject(
								"select count(*) from report_analysis_area_result where report_analysis_id=?",
								Integer.class, id));
			}
		}
		assertEquals(status, analysisStatus(id));
	}

	@Test
	void callbackDuringGetInvalidatesTheLeaseEvenWhenGetReturnsATerminalSnapshot() throws Exception {
		long id = enqueue();
		reply(202, "");
		worker.runOnce();
		now = due(id);
		var snapshot = finished(id, "SUCCEEDED");
		replies.add(exchange -> {
			progressEvents.receive(id, UUID.randomUUID(), new StepProgress(AnalysisStepCode.STRUCTURE,
					AnalysisStepStatus.PROCESSING, now, null, null, null));
			send(exchange, 200, snapshot.toString());
		});
		worker.runOnce();
		assertEquals("PROCESSING", stepStatus(id, "STRUCTURE"));
		assertEquals("PENDING", stepStatus(id, "REPORT_GENERATION"));
		assertEquals("CHECK_PROGRESS", action(id));
		assertNull(jdbc.queryForObject("select ai_finished_at from report_analysis where id=?", Instant.class, id));
		now = due(id);
		replies.add(exchange -> {
			finishedEvents.receive(id, UUID.randomUUID(), json.treeToValue(snapshot, AnalysisFinishedSnapshot.class));
			send(exchange, 503, "");
		});
		worker.runOnce();
		assertEquals("PROCESSING", stepStatus(id, "REPORT_GENERATION"));
		assertEquals(0,
				jdbc.queryForObject("select count(*) from analysis_dispatch where analysis_id=?", Integer.class, id));
	}

	@Test
	void missingStoredStepDuringRecoveryKeepsTheDispatchEligibleForRetry() throws Exception {
		long id = enqueue();
		reply(202, "");
		worker.runOnce();
		now = due(id);
		int before = version(id);
		jdbc.update("delete from report_analysis_step where report_analysis_id=? and step_code='STRUCTURE'", id);
		var running = json.createObjectNode().put("analysisId", id).put("status", "RUNNING");
		running.putArray("steps")
				.addObject()
				.put("stepCode", "STRUCTURE")
				.put("status", "PROCESSING")
				.put("startedAt", now.toString());
		reply(200, running.toString());
		var failure = assertThrows(AnalysisException.class, worker::runOnce);
		assertEquals(AnalysisErrorCode.ANALYSIS_STEPS_INCOMPLETE, failure.getBaseErrorCode());
		assertEquals("CHECK_PROGRESS", action(id));
		assertEquals(before, version(id));

		jdbc.update(
				"insert into report_analysis_step(report_analysis_id,step_code,status) values (?,'STRUCTURE','PENDING')",
				id);
		now = due(id);
		reply(200, running.toString());
		assertTrue(worker.runOnce());
		assertEquals("PROCESSING", stepStatus(id, "STRUCTURE"));
	}

	@Test
	void conflictingTerminalResultRollsBackRestoredStepsAndKeepsAReviewableDispatch() throws Exception {
		long id = enqueue();
		reply(202, "");
		worker.runOnce();
		progressEvents.receive(id, UUID.randomUUID(),
				new StepProgress(AnalysisStepCode.SCORING, AnalysisStepStatus.FAILED,
						now, now, "SCORING_FAILED", "채점 실패"));
		int before = version(id);
		now = due(id);
		reply(200, finished(id, "SUCCEEDED").toString());
		worker.runOnce();
		assertEquals("REVIEW_REQUIRED", action(id));
		assertEquals("INCONSISTENT_AI_STATUS", error(id));
		assertEquals(before, version(id));
		assertEquals("PENDING", stepStatus(id, "STRUCTURE"));
		assertEquals("FAILED", stepStatus(id, "SCORING"));
		assertEquals(0, jdbc.queryForObject(
				"select count(*) from report_analysis_area_result where report_analysis_id=?", Integer.class, id));
	}

	@Test
	void restartedWorkerReclaimsProgressAndDiscardsTheExpiredWorkersSnapshot() throws Exception {
		long id = enqueue();
		reply(202, "");
		worker.runOnce();
		now = due(id);
		var old = jobs.claim(now, now.plusSeconds(35)).orElseThrow();
		assertFalse(worker.runOnce());
		now = now.plusSeconds(35);
		var current = jobs.claim(now, now.plusSeconds(35)).orElseThrow();
		var terminal = json.treeToValue(finished(id, "SUCCEEDED"), AnalysisFinishedSnapshot.class);
		recovery.restoreFinished(old, terminal);
		jobs.requireReview(old, now, "STALE");
		assertEquals("PENDING", stepStatus(id, "REPORT_GENERATION"));
		assertEquals("CHECK_PROGRESS", action(id));
		recovery.restoreFinished(current, terminal);
		assertEquals("PROCESSING", stepStatus(id, "REPORT_GENERATION"));
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"{\"analysisId\":%d,\"status\":\"SUCCEEDED\",\"steps\":[]}",
		"{\"analysisId\":%d,\"status\":\"RUNNING\",\"steps\":[null]}",
		"{\"analysisId\":%d,\"status\":\"RUNNING\",\"steps\":[{\"stepCode\":\"REPORT_GENERATION\",\"status\":\"PENDING\"}]}",
		"{\"analysisId\":%d,\"status\":\"RUNNING\",\"steps\":[%s,%s]}",
		"{\"analysisId\":%d,\"status\":\"QUEUED\",\"steps\":[%s]}"
	})
	void rejectsInvalidStatusWithoutChangingPreviouslySavedProgress(String body) throws Exception {
		long id = enqueue();
		reply(202, "");
		worker.runOnce();
		now = due(id);
		String step = "{\"stepCode\":\"STRUCTURE\",\"status\":\"PROCESSING\",\"startedAt\":\"" + now + "\"}";
		reply(200, body.formatted(id, step, step));
		worker.runOnce();
		assertEquals("REVIEW_REQUIRED", action(id));
		assertEquals("INVALID_STATUS_RESPONSE", error(id));
		assertEquals("PENDING", stepStatus(id, "STRUCTURE"));
		assertEquals(1, version(id));
	}

	private ObjectNode finished(long id, String status) {
		var end = now.plusSeconds(10);
		var snapshot = json.createObjectNode()
				.put("analysisId", id)
				.put("status", status)
				.put("finishedAt", end.toString());
		var steps = snapshot.putArray("steps");
		for (var code : AnalysisStepCode.values()) {
			if (code == AnalysisStepCode.REPORT_GENERATION) {
				continue;
			}
			var step = steps.addObject().put("stepCode", code.name()).put("finishedAt", end.toString());
			if (status.equals("SUCCEEDED") || status.equals("PARTIAL_FAILED") && code == AnalysisStepCode.STRUCTURE) {
				step.put("status", "SUCCEEDED").put("startedAt", now.toString());
			} else if (!status.equals("CANCELLED") && code == AnalysisStepCode.REGULATION) {
				step.put("status", "FAILED")
						.put("startedAt", now.toString())
						.put("failureCode", "CHECK_FAILED")
						.put("failureReason", "검사 실패");
			} else {
				step.put("status", "SKIPPED");
			}
		}
		if (status.equals("FAILED") || status.equals("PARTIAL_FAILED")) {
			snapshot.put("failureCode", "AI_FAILED").put("failureReason", "검사 실패");
		}
		if (status.equals("SUCCEEDED") || status.equals("PARTIAL_FAILED")) {
			var result = snapshot.putObject("result");
			result.putArray("issueGroups");
			var areas = result.putArray("areaResults");
			if (status.equals("SUCCEEDED")) {
				result.put("totalScore", 90);
				for (var code : AnalysisAreaCode.values()) {
					areas.addObject().put("areaCode", code.name());
				}
			} else {
				areas.addObject().put("areaCode", "STRUCTURE");
			}
		}
		return snapshot;
	}

	private String stepStatus(long id, String code) {
		return jdbc.queryForObject("select status from report_analysis_step where report_analysis_id=? and step_code=?",
				String.class, id, code);
	}

	private int version(long id) {
		return jdbc.queryForObject("select progress_version from report_analysis where id=?", Integer.class, id);
	}

	private long enqueue() {
		long report = jdbc.queryForObject("insert into report(member_id,report_type) values (?,'PLAN') returning id",
				Long.class, member);
		reports.add(report);
		long input =
				jdbc.queryForObject("insert into report_content(report_id,content) values (?,?::jsonb) returning id",
						Long.class, report, content);
		long id = jdbc.queryForObject("""
				insert into report_analysis(content_id,request_key,ruleset_version,prompt_version,status)
				values (?,?,'rules-v1','prompt-v1','PENDING') returning id
				""", Long.class, input, UUID.randomUUID());
		analyses.add(id);
		for (var code : AnalysisStepCode.values()) {
			jdbc.update("insert into report_analysis_step(report_analysis_id,step_code,status) values (?,?,'PENDING')",
					id, code.name());
		}
		jobs.enqueue(id);
		Instant readyAt = due(id);
		if (now == null || now.isBefore(readyAt)) {
			now = readyAt;
		}
		return id;
	}

	private void status(long id, String status) {
		reply(200, "{\"analysisId\":" + id + ",\"status\":\"" + status + "\",\"steps\":[]}");
	}

	private void missing() {
		reply(404, "{\"error\":{\"code\":\"ANALYSIS_NOT_ACCEPTED\"}}");
	}

	private List<String> methods() {
		return calls.stream().map(Call::method).toList();
	}

	private void reply(int code, String body) {
		replies.add(exchange -> send(exchange, code, body));
	}

	private void send(HttpExchange exchange, int code, String body) throws IOException {
		var bytes = body.getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().set("Content-Type", "application/json");
		exchange.sendResponseHeaders(code, bytes.length == 0 ? -1 : bytes.length);
		if (bytes.length > 0) {
			exchange.getResponseBody().write(bytes);
		}
	}

	private void assertAccepted(long id, Instant next) {
		assertEquals("PROCESSING", analysisStatus(id));
		assertEquals("CHECK_PROGRESS", action(id));
		assertEquals(next, due(id));
		assertNull(error(id));
	}

	private String analysisStatus(long id) {
		return jdbc.queryForObject("select status from report_analysis where id=?", String.class, id);
	}

	private String action(long id) {
		return jdbc.queryForObject("select next_action from analysis_dispatch where analysis_id=?", String.class, id);
	}

	private Instant due(long id) {
		return jdbc.queryForObject("select next_attempt_at from analysis_dispatch where analysis_id=?",
				(rs, row) -> rs.getTimestamp(1).toInstant(), id);
	}

	private String error(long id) {
		return jdbc.queryForObject("select last_error from analysis_dispatch where analysis_id=?", String.class, id);
	}
}
