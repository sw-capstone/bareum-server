package com.bareum.server.domain.analysis;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

import com.bareum.server.domain.analysis.dto.request.AnalysisProgressEventRequest;
import com.bareum.server.domain.analysis.enums.AnalysisStepCode;
import com.bareum.server.domain.analysis.enums.AnalysisStepStatus;
import com.bareum.server.domain.analysis.repository.AnalysisDispatchRepository;

import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
	properties = {"analysis.callback.token=test-callback-token", "analysis.dispatch.token=test-dispatch-token",
		"ANALYSIS_DISPATCH_PROGRESS_CHECK_DELAY=8m"})
class AnalysisProgressEventIntegrationTests {
	private static final String CALLBACK_TOKEN = "test-callback-token";
	private static final Instant START = Instant.parse("2026-12-01T00:00:00Z");
	private static final Instant END = START.plusSeconds(12);

	@Autowired
	private JdbcTemplate jdbcTemplate;
	@Autowired
	private AnalysisDispatchRepository analysisDispatchRepository;
	@Autowired
	private JsonMapper jsonMapper;
	@LocalServerPort
	private int port;
	private final HttpClient httpClient = HttpClient.newHttpClient();
	private long memberId;
	private long reportId;
	private long contentId;
	private long analysisId;

	@BeforeEach
	void registerAnalysis() throws Exception {
		memberId = jdbcTemplate.queryForObject(
				"insert into member(email,name,signup_method) values (?,'test','LOCAL') returning id",
				Long.class, UUID.randomUUID() + "@example.invalid");
		reportId = jdbcTemplate.queryForObject(
				"insert into report(member_id,report_type) values (?,'PLAN') returning id", Long.class, memberId);
		var content = Files.readString(Path.of("packages/contracts/report-content/1.0.0/examples/pdf.example.json"));
		contentId = jdbcTemplate.queryForObject(
				"insert into report_content(report_id,content) values (?,?::jsonb) returning id", Long.class, reportId,
				content);
		analysisId = jdbcTemplate.queryForObject("""
				insert into report_analysis(content_id, request_key, ruleset_version, prompt_version, status)
				values (?, ?, 'rules', 'prompt', 'PENDING') returning id
				""", Long.class, contentId, UUID.randomUUID());
		for (var code : AnalysisStepCode.values()) {
			jdbcTemplate.update(
					"insert into report_analysis_step(report_analysis_id,step_code,status) values (?,?,'PENDING')",
					analysisId, code.name());
		}
		analysisDispatchRepository.enqueue(analysisId);
	}

	@AfterEach
	void cleanUp() {
		httpClient.close();
		jdbcTemplate.update("delete from report_analysis_step where report_analysis_id=?", analysisId);
		jdbcTemplate.update("delete from report_analysis where id=?", analysisId);
		jdbcTemplate.update("delete from report_content where id=?", contentId);
		jdbcTemplate.update("delete from report where id=?", reportId);
		jdbcTemplate.update("delete from member where id=?", memberId);
	}

	@Test
	void concurrentDuplicateBeforeReceiptCommitsOnceAndSupersedesTheDispatchClaim() throws Exception {
		var claim = claim();
		var completed = event(AnalysisStepCode.STRUCTURE, AnalysisStepStatus.SUCCEEDED, START, END);
		var before = Instant.now();
		var first = send(analysisId, completed, CALLBACK_TOKEN);
		var second = send(analysisId, completed, CALLBACK_TOKEN);
		assertEquals(204, first.get(10, TimeUnit.SECONDS).statusCode());
		assertEquals(204, second.get(10, TimeUnit.SECONDS).statusCode());
		var nextCheck = jdbcTemplate.queryForObject("select next_attempt_at from analysis_dispatch where analysis_id=?",
				(rs, row) -> rs.getTimestamp(1).toInstant(), analysisId);
		assertFalse(nextCheck.isBefore(before.plus(Duration.ofMinutes(8)).minusSeconds(1)));
		assertFalse(nextCheck.isAfter(Instant.now().plus(Duration.ofMinutes(8)).plusSeconds(1)));
		assertEquals(1, receiptCount());
		assertEquals(1, version());
		assertEquals("PROCESSING", analysisStatus());
		assertEquals("SUCCEEDED", stepStatus("STRUCTURE"));
		assertEquals(START, jdbcTemplate.queryForObject(
				"select started_at from report_analysis_step where report_analysis_id=? and step_code='STRUCTURE'",
				(rs, row) -> rs.getTimestamp(1).toInstant(), analysisId));
		analysisDispatchRepository.retry(claim, Instant.now(), "TIMEOUT");
		analysisDispatchRepository.accepted(claim, Instant.now(), Instant.now());
		assertFalse(analysisDispatchRepository.requireReview(claim, Instant.now(), "STALE"));
		assertEquals("CHECK_PROGRESS", jdbcTemplate.queryForObject(
				"select next_action from analysis_dispatch where analysis_id=? and lease_token is null and last_error is null",
				String.class, analysisId));
		assertEquals(1, version());

		var lateStart = event(AnalysisStepCode.STRUCTURE, AnalysisStepStatus.PROCESSING, START, null);
		assertEquals(204, post(lateStart));
		assertEquals(2, receiptCount());
		assertEquals(1, version());
		assertEquals("SUCCEEDED", stepStatus("STRUCTURE"));
		assertEquals(nextCheck,
				jdbcTemplate.queryForObject("select next_attempt_at from analysis_dispatch where analysis_id=?",
						(rs, row) -> rs.getTimestamp(1).toInstant(), analysisId));
	}

	@Test
	void recordsConcurrentStepsAfterReceiptAndPreservesFailureDetails() throws Exception {
		analysisDispatchRepository.accepted(claim(), START, END);
		var processing = event(AnalysisStepCode.STRUCTURE, AnalysisStepStatus.PROCESSING, START, null);
		var skipped = event(AnalysisStepCode.REGULATION, AnalysisStepStatus.SKIPPED, null, END);
		var first = send(analysisId, processing, CALLBACK_TOKEN);
		var second = send(analysisId, skipped, CALLBACK_TOKEN);
		assertEquals(204, first.get(10, TimeUnit.SECONDS).statusCode());
		assertEquals(204, second.get(10, TimeUnit.SECONDS).statusCode());
		assertEquals(3, version());
		var failed = new AnalysisProgressEventRequest(UUID.randomUUID(), AnalysisStepCode.STRUCTURE,
				AnalysisStepStatus.FAILED, START, END, "MODEL_ERROR", "model unavailable");
		assertEquals(204, post(failed));
		assertEquals("PROCESSING", analysisStatus());
		assertEquals("FAILED", stepStatus("STRUCTURE"));
		assertEquals("SKIPPED", stepStatus("REGULATION"));
		assertEquals(1, jdbcTemplate.queryForObject("""
				select count(*) from report_analysis_step where report_analysis_id=? and step_code='STRUCTURE'
				and failure_code='MODEL_ERROR' and failure_reason='model unavailable' and finished_at=?
				""", Integer.class, analysisId, java.sql.Timestamp.from(END)));
		assertEquals(4, version());

		var conflicting = event(AnalysisStepCode.STRUCTURE, AnalysisStepStatus.SUCCEEDED, START, END);
		assertEquals(422, post(conflicting));
		assertEquals(3, receiptCount());
		assertEquals(4, version());
	}

	@Test
	void validatesDedicatedCredentialAndStepBeforeApplyingAnyChanges() throws Exception {
		var processing = event(AnalysisStepCode.STRUCTURE, AnalysisStepStatus.PROCESSING, START, null);
		assertEquals(401, send(analysisId, processing, null).get().statusCode());
		assertEquals(401, send(analysisId, processing, "test-dispatch-token").get().statusCode());
		assertEquals(404, send(Long.MAX_VALUE, processing, CALLBACK_TOKEN).get().statusCode());
		assertEquals(422, post(event(AnalysisStepCode.REPORT_GENERATION, AnalysisStepStatus.SUCCEEDED, START, END)));
		assertEquals(422, post(event(AnalysisStepCode.SCORING, AnalysisStepStatus.FAILED, START, END)));
		assertEquals(422, post(event(AnalysisStepCode.SCORING, AnalysisStepStatus.SUCCEEDED, END, START)));
		assertEquals(0, receiptCount());
		assertEquals(0, version());
		assertEquals("PENDING", analysisStatus());
	}

	@Test
	void rollsBackEventStepAndVersionTogetherAndAcceptsRedelivery() throws Exception {
		var completed = event(AnalysisStepCode.SUGGESTION, AnalysisStepStatus.SUCCEEDED, START, END);
		jdbcTemplate.update("delete from analysis_dispatch where analysis_id=?", analysisId);
		assertEquals(500, post(completed));
		assertEquals("PENDING", stepStatus("SUGGESTION"));
		assertEquals("PENDING", analysisStatus());
		assertEquals(0, version());
		assertEquals(0, receiptCount());

		analysisDispatchRepository.enqueue(analysisId);
		assertEquals(204, post(completed));
		assertEquals(1, version());
		assertEquals(1, receiptCount());
	}

	@Test
	void lateEventCannotRestartCancelledAnalysis() throws Exception {
		jdbcTemplate.update("update report_analysis set status='CANCELLED' where id=?", analysisId);
		assertEquals(204, post(event(AnalysisStepCode.SCORING, AnalysisStepStatus.PROCESSING, START, null)));
		assertEquals("CANCELLED", analysisStatus());
		assertEquals("PENDING", stepStatus("SCORING"));
		assertEquals(0, version());
	}

	private AnalysisDispatchRepository.Job claim() {
		var now = Instant.now();
		var claim = analysisDispatchRepository.claim(now, now.plusSeconds(35)).orElseThrow();
		assertEquals(analysisId, claim.analysisId());
		return claim;
	}

	private AnalysisProgressEventRequest
			event(AnalysisStepCode code, AnalysisStepStatus status, Instant startedAt, Instant finishedAt) {
		return new AnalysisProgressEventRequest(UUID.randomUUID(), code, status, startedAt, finishedAt, null, null);
	}

	private int post(AnalysisProgressEventRequest event) throws Exception {
		return send(analysisId, event, CALLBACK_TOKEN).get(10, TimeUnit.SECONDS).statusCode();
	}

	private CompletableFuture<HttpResponse<Void>> send(long id, AnalysisProgressEventRequest event, String token) {
		var url = URI.create("http://127.0.0.1:" + port + "/internal/v1/analyses/" + id + "/events");
		var request =
				HttpRequest.newBuilder(url).header("Content-Type", "application/json").timeout(Duration.ofSeconds(10));
		if (token != null) {
			request.header("Authorization", "Bearer " + token);
		}
		return httpClient.sendAsync(
				request.POST(HttpRequest.BodyPublishers.ofString(jsonMapper.writeValueAsString(event))).build(),
				HttpResponse.BodyHandlers.discarding());
	}

	private long version() {
		return jdbcTemplate.queryForObject("select progress_version from report_analysis where id=?", Long.class,
				analysisId);
	}

	private int receiptCount() {
		return jdbcTemplate.queryForObject("select count(*) from analysis_progress_event where analysis_id=?",
				Integer.class, analysisId);
	}

	private String stepStatus(String code) {
		return jdbcTemplate.queryForObject(
				"select status from report_analysis_step where report_analysis_id=? and step_code=?", String.class,
				analysisId, code);
	}

	private String analysisStatus() {
		return jdbcTemplate.queryForObject("select status from report_analysis where id=?", String.class, analysisId);
	}
}
