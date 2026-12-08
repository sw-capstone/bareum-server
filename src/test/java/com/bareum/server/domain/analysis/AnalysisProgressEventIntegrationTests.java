package com.bareum.server.domain.analysis;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.reset;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import com.bareum.server.domain.analysis.dto.request.AnalysisProgressEventRequest;
import com.bareum.server.domain.analysis.enums.AnalysisStepCode;
import com.bareum.server.domain.analysis.enums.AnalysisStepStatus;
import com.bareum.server.domain.analysis.generation.AnalysisReportGenerationJob;
import com.bareum.server.domain.analysis.repository.AnalysisDispatchRepository;
import com.bareum.server.domain.analysis.repository.ReportAnalysisStepRepository;
import com.bareum.server.domain.analysis.service.command.AnalysisStartService;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
	properties = {"analysis.callback.token=test-callback-token", "analysis.dispatch.enabled=false",
		"analysis.dispatch.token=test-dispatch-token", "ANALYSIS_DISPATCH_PROGRESS_CHECK_DELAY=8m"})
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
	@Autowired
	private AnalysisReportGenerationJob analysisReportGenerationJob;
	@Autowired
	private AnalysisStartService starts;
	@MockitoSpyBean
	private ReportAnalysisStepRepository steps;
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
		jdbcTemplate.update("delete from analysis_result_report where report_analysis_id=?", analysisId);
		jdbcTemplate.update("delete from report_analysis_area_result where report_analysis_id=?", analysisId);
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
	void requiresAnExplicitEventTypeBeforeRecordingProgress() throws Exception {
		var event = jsonMapper.createObjectNode()
				.put("eventId", UUID.randomUUID().toString())
				.put("stepCode", "STRUCTURE")
				.put("status", "PROCESSING")
				.put("startedAt", START.toString());
		assertEquals(400, post(event));
		assertEquals(400, post(event.putNull("eventType")));
		assertEquals(400, post(event.put("eventType", "STEP_PROGRES")));
		assertEquals(0, receiptCount());
		assertEquals(0, version());
		assertEquals("PENDING", stepStatus("STRUCTURE"));

		assertEquals(204, post(event.put("eventType", "STEP_PROGRESS")));
		assertEquals(1, receiptCount());
		assertEquals("PROCESSING", stepStatus("STRUCTURE"));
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
	void callbacksDistinguishMissingStepsFromADeletedReport() throws Exception {
		jdbcTemplate.update("delete from report_analysis_step where report_analysis_id=?", analysisId);
		var callbacks = List.of(event(AnalysisStepCode.STRUCTURE, AnalysisStepStatus.PROCESSING, START, null),
				finishedEvent("SUCCEEDED"));
		for (Object callback : callbacks) {
			var response = send(analysisId, callback, CALLBACK_TOKEN).get(10, TimeUnit.SECONDS);
			assertEquals(500, response.statusCode());
			assertEquals("ANALYSIS-0023", jsonMapper.readTree(response.body()).required("code").asString());
		}
		assertEquals(0, receiptCount());
		assertEquals(0, version());

		jdbcTemplate.update("update report set deleted_at=now() where id=?", reportId);
		for (Object callback : callbacks) {
			var response = send(analysisId, callback, CALLBACK_TOKEN).get(10, TimeUnit.SECONDS);
			assertEquals(404, response.statusCode());
			assertEquals("ANALYSIS-0014", jsonMapper.readTree(response.body()).required("code").asString());
		}
	}

	@Test
	void rollsBackEventStepAndVersionTogetherAndAcceptsRedelivery() throws Exception {
		var completed = event(AnalysisStepCode.SUGGESTION, AnalysisStepStatus.SUCCEEDED, START, END);
		jdbcTemplate.update("delete from analysis_dispatch where analysis_id=?", analysisId);
		var response = send(analysisId, completed, CALLBACK_TOKEN).get(10, TimeUnit.SECONDS);
		assertEquals(500, response.statusCode());
		assertEquals("ANALYSIS-0024", jsonMapper.readTree(response.body()).required("code").asString());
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

	@Test
	void finishedSnapshotRestoresMissedStepsAndGeneratesOnlyOneReport() throws Exception {
		var event = finishedEvent("SUCCEEDED");
		assertEquals(401, send(analysisId, event, null).get().statusCode());
		var first = send(analysisId, event, CALLBACK_TOKEN);
		var duplicate = send(analysisId, event, CALLBACK_TOKEN);
		assertEquals(204, first.get().statusCode());
		assertEquals(204, duplicate.get().statusCode());
		assertEquals(1, receiptCount());
		assertEquals(1, version());
		assertEquals("PROCESSING", analysisStatus());
		assertEquals("PROCESSING", stepStatus("REPORT_GENERATION"));
		assertEquals("SUCCEEDED", stepStatus("SCORING"));
		assertEquals(4, areaCount());
		assertEquals(0, reportCount());
		assertEquals(0, jdbcTemplate.queryForObject("select count(*) from analysis_dispatch where analysis_id=?",
				Integer.class, analysisId));
		assertEquals("example",
				jdbcTemplate.queryForObject(
						"select ai_issue_groups #>> '{0,futureField}' from report_analysis where id=?", String.class,
						analysisId));

		event.put("eventId", UUID.randomUUID().toString());
		assertEquals(204, post(event));
		assertEquals(204, post(event(AnalysisStepCode.STRUCTURE, AnalysisStepStatus.PROCESSING, START, null)));
		assertEquals(1, version());
		analysisReportGenerationJob.generateNext();
		assertEquals("SUCCEEDED", analysisStatus());
		assertEquals("SUCCEEDED", stepStatus("REPORT_GENERATION"));
		assertEquals(2, version());
		assertEquals(204, post(event));
		analysisReportGenerationJob.generateNext();
		assertEquals(1, reportCount());
	}

	@ParameterizedTest
	@CsvSource({"10,8,2", "10,3,1", "0,0,0"})
	void storesCoverageFromFinishedCallback(int total, int evaluated, int undetermined) throws Exception {
		var event = finishedEvent("SUCCEEDED");
		((ObjectNode)event.at("/snapshot/result")).putObject("validationCoverage")
				.put("totalChecks", total)
				.put("evaluatedChecks", evaluated)
				.put("undeterminedChecks", undetermined);
		assertEquals(204, post(event));
		assertEquals(1, jdbcTemplate.queryForObject("""
				select count(*) from report_analysis where id=? and total_checks=? and evaluated_checks=?
				    and undetermined_checks=?
				""", Integer.class, analysisId, total, evaluated, undetermined));
	}

	@Test
	void invalidCoverageDoesNotConsumeEventAndExplicitNullCanBeRedelivered() throws Exception {
		var event = finishedEvent("SUCCEEDED");
		var result = (ObjectNode)event.at("/snapshot/result");
		var coverage = result.putObject("validationCoverage").put("totalChecks", 10).put("evaluatedChecks", 8);
		assertEquals(400, post(event));
		coverage.put("undeterminedChecks", 3);
		assertEquals(400, post(event));
		coverage.put("undeterminedChecks", -1);
		assertEquals(400, post(event));
		coverage.put("undeterminedChecks", 1.5);
		assertEquals(400, post(event));
		assertEquals(0, receiptCount());
		result.putNull("validationCoverage");
		assertEquals(204, post(event));
		assertEquals(1, jdbcTemplate.queryForObject("""
				select count(*) from report_analysis where id=? and total_checks is null and evaluated_checks is null
				    and undetermined_checks is null
				""", Integer.class, analysisId));
	}

	@Test
	void partialFailurePreservesAvailableResultsAndOriginalAiCompletionTime() throws Exception {
		analysisDispatchRepository.accepted(claim(), END.plusSeconds(1), END.plusSeconds(300));
		assertEquals(204, post(finishedEvent("PARTIAL_FAILED")));
		assertEquals("PARTIAL_FAILED", analysisStatus());
		assertEquals("SUCCEEDED", stepStatus("STRUCTURE"));
		assertEquals("FAILED", stepStatus("REGULATION"));
		assertEquals("SKIPPED", stepStatus("REPORT_GENERATION"));
		assertEquals(1, areaCount());
		assertEquals(0, reportCount());
		assertEquals(1, jdbcTemplate.queryForObject("""
				select count(*) from report_analysis where id=? and total_score is null and failure_code='CHECK_FAILED'
				  and ai_finished_at=? and total_checks is null
				  and evaluated_checks is null and undetermined_checks is null
				""", Integer.class, analysisId, java.sql.Timestamp.from(END)));
	}

	@Test
	void invalidSnapshotsCanBeCorrectedAndRedeliveredWithTheSameId() throws Exception {
		var event = finishedEvent("SUCCEEDED");
		ObjectNode snapshot = (ObjectNode)event.path("snapshot");
		snapshot.put("analysisId", analysisId + 1);
		assertEquals(422, post(event));
		snapshot.put("analysisId", analysisId);
		var steps = (tools.jackson.databind.node.ArrayNode)snapshot.path("steps");
		var last = steps.remove(5);
		assertEquals(422, post(event));
		steps.add(steps.get(0));
		assertEquals(422, post(event));
		assertEquals(0, receiptCount());
		assertEquals(0, areaCount());
		assertEquals("PENDING", analysisStatus());
		steps.set(5, last);
		assertEquals(204, post(event));
	}

	@Test
	void failedInspectionWithoutResultsSkipsReportGeneration() throws Exception {
		var event = finishedEvent("PARTIAL_FAILED");
		var snapshot = (ObjectNode)event.path("snapshot");
		snapshot.put("status", "FAILED");
		snapshot.remove("result");
		snapshot.withArray("steps")
				.set(0, jsonMapper.valueToTree(Map.of("stepCode", "STRUCTURE", "status", "SKIPPED",
						"finishedAt", END)));
		assertEquals(204, post(event));
		assertEquals("FAILED", analysisStatus());
		assertEquals("SKIPPED", stepStatus("REPORT_GENERATION"));
		assertEquals(0, areaCount());
		assertEquals(0, reportCount());
	}

	@Test
	void conflictWithRecordedStepRollsBackTheEntireSnapshot() throws Exception {
		assertEquals(204, post(new AnalysisProgressEventRequest(UUID.randomUUID(), AnalysisStepCode.REGULATION,
				AnalysisStepStatus.FAILED, START, END, "LOOKUP_TIMEOUT", "규정 조회 시간 초과")));
		var event = finishedEvent("SUCCEEDED");
		assertEquals(422, post(event));
		assertEquals(1, receiptCount());
		assertEquals(1, version());
		assertEquals("PENDING", stepStatus("STRUCTURE"));
		assertEquals(0, areaCount());
		var corrected = finishedEvent("PARTIAL_FAILED").put("eventId", event.path("eventId").asString());
		assertEquals(204, post(corrected));
		assertEquals("PARTIAL_FAILED", analysisStatus());
	}

	@Test
	void cancelledSnapshotDiscardsResultsAndScore() throws Exception {
		var event = finishedEvent("SUCCEEDED");
		((ObjectNode)event.path("snapshot")).put("status", "CANCELLED");
		((ObjectNode)event.at("/snapshot/result")).putObject("validationCoverage")
				.put("totalChecks", 10)
				.put("evaluatedChecks", 8)
				.put("undeterminedChecks", 2);
		assertEquals(204, post(event));
		assertEquals("CANCELLED", analysisStatus());
		assertEquals("CANCELLED", stepStatus("REPORT_GENERATION"));
		assertEquals(0, areaCount());
		assertEquals(0, reportCount());
		assertEquals(1, jdbcTemplate.queryForObject("""
				select count(*) from report_analysis where id=? and total_score is null and ai_issue_groups is null
				  and total_checks is null and evaluated_checks is null and undetermined_checks is null
				""", Integer.class, analysisId));
	}

	@Test
	void reportStorageIsRetriedOnceWithoutLosingTheCommittedAiResults() throws Exception {
		assertEquals(204, post(finishedEvent("SUCCEEDED")));
		var initialAttempt = steps.findNextReportGeneration().orElseThrow();
		var trigger = "fail_test_report_" + analysisId;
		jdbcTemplate.execute("""
				create function %s() returns trigger language plpgsql as $$
				begin raise exception 'temporary report storage failure' using errcode = '40001'; end; $$
				""".formatted(trigger));
		try {
			jdbcTemplate.execute("""
					create trigger %s before insert on analysis_result_report for each row
					when (new.report_analysis_id = %d) execute function %s()
					""".formatted(trigger, analysisId, trigger));
			analysisReportGenerationJob.generateNext();
			assertEquals("PROCESSING", analysisStatus());
			assertEquals(1,
					jdbcTemplate.queryForObject(
							"""
									select retry_count from report_analysis_step where report_analysis_id=? and step_code='REPORT_GENERATION'
									""",
							Integer.class, analysisId));
			analysisReportGenerationJob.generateNext();
			assertEquals("REPORT_GENERATION_FAILED", analysisStatus());
			assertEquals("FAILED", stepStatus("REPORT_GENERATION"));
			assertEquals(0, reportCount());
			assertEquals(4, areaCount());
			assertEquals(90, jdbcTemplate.queryForObject("select total_score from report_analysis where id=?",
					Integer.class, analysisId));
			assertEquals(204, post(finishedEvent("SUCCEEDED")));
			analysisReportGenerationJob.generateNext();
			assertEquals("REPORT_GENERATION_FAILED", analysisStatus());

			var key = UUID.randomUUID();
			assertEquals(analysisId, starts.retry(memberId, analysisId, key));
			// 두 요청 모두 첫 시도(retry_count=0)인 경우에도 이전 워커가 현재 요청을 실패 처리할 수 없다.
			doReturn(Optional.of(initialAttempt)).when(steps).findNextReportGeneration();
			analysisReportGenerationJob.generateNext();
			reset(steps);
			assertEquals(0, steps.findNextReportGeneration().orElseThrow().getRetryCount());
			analysisReportGenerationJob.generateNext();
			assertEquals("PROCESSING", analysisStatus());
			analysisReportGenerationJob.generateNext();
			assertEquals("REPORT_GENERATION_FAILED", analysisStatus());
			assertEquals(analysisId, starts.retry(memberId, analysisId, key));
			assertEquals("REPORT_GENERATION_FAILED", analysisStatus());
			assertEquals(analysisId, starts.retry(memberId, analysisId, UUID.randomUUID()));
		} finally {
			jdbcTemplate.execute("drop function " + trigger + "() cascade");
		}
		analysisReportGenerationJob.generateNext();
		assertEquals("SUCCEEDED", analysisStatus());
		assertEquals(1, reportCount());
		assertEquals(4, areaCount());
	}

	private int areaCount() {
		return jdbcTemplate.queryForObject(
				"select count(*) from report_analysis_area_result where report_analysis_id=?", Integer.class,
				analysisId);
	}

	private int reportCount() {
		return jdbcTemplate.queryForObject("select count(*) from analysis_result_report where report_analysis_id=?",
				Integer.class, analysisId);
	}

	private ObjectNode finishedEvent(String status) {
		boolean success = status.equals("SUCCEEDED");
		var steps = new ArrayList<Map<String, Object>>();
		for (var code : List.of("STRUCTURE", "REGULATION", "EXPRESSION", "CONSISTENCY", "SUGGESTION", "SCORING")) {
			if (success || code.equals("STRUCTURE")) {
				steps.add(Map.of("stepCode", code, "status", "SUCCEEDED", "startedAt", START, "finishedAt", END));
			} else if (code.equals("REGULATION")) {
				steps.add(Map.of("stepCode", code, "status", "FAILED", "startedAt", START, "finishedAt", END,
						"failureCode", "LOOKUP_TIMEOUT", "failureReason", "규정 조회 시간 초과"));
			} else {
				steps.add(Map.of("stepCode", code, "status", "SKIPPED", "finishedAt", END));
			}
		}
		var snapshot = jsonMapper.createObjectNode()
				.put("analysisId", analysisId)
				.put("status", status)
				.put("finishedAt", END.toString());
		snapshot.set("steps", jsonMapper.valueToTree(steps));
		var result = snapshot.putObject("result");
		if (success) {
			result.put("totalScore", 90);
		} else {
			snapshot.put("failureCode", "CHECK_FAILED").put("failureReason", "일부 검사를 완료하지 못했습니다.");
			result.putNull("totalScore");
		}
		var areas = result.putArray("areaResults");
		for (String code : success ? List.of("STRUCTURE", "REGULATION", "EXPRESSION", "CONSISTENCY")
				: List.of("STRUCTURE")) {
			areas.addObject().put("areaCode", code);
		}
		result.putArray("issueGroups").addObject().put("futureField", "example");
		var event = jsonMapper.createObjectNode()
				.put("eventId", UUID.randomUUID().toString())
				.put("eventType", "ANALYSIS_FINISHED");
		event.set("snapshot", snapshot);
		return event;
	}

	private AnalysisProgressEventRequest
			event(AnalysisStepCode code, AnalysisStepStatus status, Instant startedAt, Instant finishedAt) {
		return new AnalysisProgressEventRequest(UUID.randomUUID(), code, status, startedAt, finishedAt, null, null);
	}

	private int post(Object event) throws Exception {
		return send(analysisId, event, CALLBACK_TOKEN).get(10, TimeUnit.SECONDS).statusCode();
	}

	private CompletableFuture<HttpResponse<String>> send(long id, Object event, String token) {
		var url = URI.create("http://127.0.0.1:" + port + "/internal/v1/analyses/" + id + "/events");
		var request =
				HttpRequest.newBuilder(url).header("Content-Type", "application/json").timeout(Duration.ofSeconds(10));
		if (token != null) {
			request.header("Authorization", "Bearer " + token);
		}
		return httpClient.sendAsync(
				request.POST(HttpRequest.BodyPublishers.ofString(jsonMapper.writeValueAsString(event))).build(),
				HttpResponse.BodyHandlers.ofString());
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
