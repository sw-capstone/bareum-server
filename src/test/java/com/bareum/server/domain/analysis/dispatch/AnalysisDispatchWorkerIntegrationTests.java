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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import com.bareum.server.domain.analysis.repository.AnalysisDispatchRepository;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
class AnalysisDispatchWorkerIntegrationTests {
	@Autowired
	private JdbcTemplate jdbc;
	@Autowired
	private AnalysisDispatchRepository jobs;
	@Value("${analysis.dispatch.progress-check-delay}")
	private Duration progressCheckDelay;
	@Autowired
	private JsonMapper json;

	private final Clock clock = mock(Clock.class);
	private Instant now;
	private final HttpClient http = HttpClient.newHttpClient();
	private final List<Call> calls = new CopyOnWriteArrayList<>();
	private final ConcurrentLinkedQueue<HttpHandler> replies = new ConcurrentLinkedQueue<>();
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
		worker = new AnalysisDispatchWorker(jobs, ai, clock, Duration.ofSeconds(35), progressCheckDelay);
		member = jdbc.queryForObject(
				"insert into member(email,name,signup_method) values (?, 'test','LOCAL') returning id",
				Long.class, UUID.randomUUID() + "@example.invalid");
		content = Files.readString(Path.of("packages/contracts/report-content/1.0.0/examples/pdf.example.json"));
	}

	@AfterEach
	void stop() {
		server.stop(0);
		http.close();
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
		status(id, "SUCCEEDED");
		worker.runOnce();
		assertEquals(List.of("GET"), methods());
		jobs.retry(claim, now, "TIMEOUT");
		assertTrue(jobs.submission(claim).isEmpty());
		assertAccepted(id, now);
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
		jobs.enqueue(id);
		Instant readyAt = due(id);
		if (now == null || now.isBefore(readyAt)) {
			now = readyAt;
		}
		return id;
	}

	private void status(long id, String status) {
		reply(200, "{\"analysisId\":" + id + ",\"status\":\"" + status + "\"}");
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
