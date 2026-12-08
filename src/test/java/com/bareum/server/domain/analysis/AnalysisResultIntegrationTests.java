package com.bareum.server.domain.analysis;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

import com.bareum.server.domain.analysis.entity.ValidationCoverage;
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
import com.bareum.server.domain.auth.service.EmailLoginCredentialService.ValidatedMember;
import com.bareum.server.domain.auth.service.LoginSessionService;
import com.bareum.server.domain.member.entity.Member;
import com.bareum.server.domain.member.repository.MemberRepository;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AnalysisResultIntegrationTests {
	@Autowired
	private JdbcTemplate jdbc;
	@Autowired
	private MemberRepository members;
	@Autowired
	private LoginSessionService sessions;
	@Autowired
	private AnalysisFinishedEventService finished;
	@Autowired
	private AnalysisProgressEventService progress;
	@Autowired
	private AnalysisDispatchRepository dispatch;
	@Autowired
	private AnalysisStatusRecoveryService recovery;
	@Autowired
	private AnalysisReportGenerationJob generation;
	@Autowired
	private JsonMapper json;
	@LocalServerPort
	private int port;
	private final HttpClient http = HttpClient.newHttpClient();
	private long owner;
	private long report;
	private long content;
	private long id;
	private String token;

	@BeforeEach
	void prepare() {
		var member = createMember();
		owner = member.getId();
		token = tokenFor(member);
		report = jdbc.queryForObject("insert into report(member_id,report_type) values (?,'PLAN') returning id",
				Long.class, owner);
		content = jdbc.queryForObject("insert into report_content(report_id,content) values (?,'{}') returning id",
				Long.class, report);
		id = jdbc.queryForObject("""
				insert into report_analysis(content_id,request_key,ruleset_version,prompt_version,status)
				values (?,?,'rules','prompt','PENDING') returning id
				""", Long.class, content, UUID.randomUUID());
		for (var code : AnalysisStepCode.values()) {
			jdbc.update("insert into report_analysis_step(report_analysis_id,step_code,status) values (?,?,'PENDING')",
					id, code.name());
		}
	}

	@AfterEach
	void cleanUp() {
		http.close();
		jdbc.update("""
				delete from issue_evidence e using issue i, issue_group g
				where e.issue_id=i.id and i.issue_group_id=g.id and g.report_analysis_id=?
				""", id);
		jdbc.update(
				"delete from issue_suggestion s using issue_group g where s.issue_group_id=g.id and g.report_analysis_id=?",
				id);
		jdbc.update("delete from issue i using issue_group g where i.issue_group_id=g.id and g.report_analysis_id=?",
				id);
		jdbc.update("delete from issue_group where report_analysis_id=?", id);
		jdbc.update("delete from analysis_result_report where report_analysis_id=?", id);
		jdbc.update("delete from report_analysis_area_result where report_analysis_id=?", id);
		jdbc.update("delete from report_analysis_step where report_analysis_id=?", id);
		jdbc.update("delete from report_analysis where id=?", id);
		jdbc.update("delete from report_content where id=?", content);
		jdbc.update("delete from report where id=?", report);
		deleteMember(owner);
	}

	@Test
	void cancellationStopsQueuedDispatchAndIgnoresLateAiEvents() throws Exception {
		dispatch.enqueue(id);
		var now = Instant.now();
		var job = dispatch.claim(now.plusSeconds(1), now.plusSeconds(10)).orElseThrow();
		var statusPath = "/api/v1/analyses/" + id + "/status";
		var poll = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + statusPath + "?afterVersion=0"))
				.header("Authorization", "Bearer " + token)
				.GET()
				.build();
		var waiting = http.sendAsync(poll, HttpResponse.BodyHandlers.ofString());

		var first = cancel(id, token);
		assertEquals(204, first.statusCode(), first.body());
		assertEquals("", first.body());
		assertEquals(204, cancel(id, token).statusCode());
		assertTrue(dispatch.submission(job).isEmpty());
		dispatch.accepted(job, now, now.plusSeconds(20));
		progress.receive(id, UUID.randomUUID(), new StepProgress(AnalysisStepCode.STRUCTURE,
				AnalysisStepStatus.PROCESSING, now, null, null, null));
		finished.receive(id, UUID.randomUUID(),
				snapshotWithCards(json.createArrayNode(), AnalysisFinishedSnapshot.Status.SUCCEEDED));

		var status = json.readTree(waiting.get(5, TimeUnit.SECONDS).body());
		assertEquals("CANCELLED", status.required("status").asString());
		assertEquals(1, status.required("version").asLong());
		assertEquals(7, status.required("steps").size());
		assertTrue(status.required("steps")
				.values()
				.stream()
				.allMatch(step -> "CANCELLED".equals(step.required("status").asString())));
		assertEquals(status, json.readTree(get(statusPath, token).body()));
		assertEquals(0,
				jdbc.queryForObject("select count(*) from analysis_dispatch where analysis_id=?", Integer.class, id));
		assertEquals(0, jdbc.queryForObject(
				"select count(*) from report_analysis_area_result where report_analysis_id=?", Integer.class, id));
		assertEquals(409, get(resultPath(id), token).statusCode());
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void cancellingFirstOrRetriedReportGenerationDiscardsItsResults(boolean retry) throws Exception {
		useExampleBody("pdf");
		var snapshot = snapshotWithCards(detailedCards(), AnalysisFinishedSnapshot.Status.SUCCEEDED);
		finished.receive(id, UUID.randomUUID(), snapshot);
		jdbc.update("update report_analysis set total_checks=2, evaluated_checks=1, undetermined_checks=1 where id=?",
				id);
		long group = cards().required("issueGroups").get(0).required("groupId").asLong();
		if (retry) {
			jdbc.update("update report_analysis set status='REPORT_GENERATION_FAILED', finished_at=now() where id=?",
					id);
			jdbc.update("""
					update report_analysis_step set status='FAILED', finished_at=now()
					where report_analysis_id=? and step_code='REPORT_GENERATION'
					""", id);
			var request =
					HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/analyses/" + id + "/retry"))
							.header("Authorization", "Bearer " + token)
							.header("Idempotency-Key", UUID.randomUUID().toString())
							.POST(HttpRequest.BodyPublishers.noBody())
							.build();
			assertEquals(202, http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
		}
		assertEquals(204, cancel(id, token).statusCode());
		generation.generateNext();
		finished.receive(id, UUID.randomUUID(), snapshot);
		assertEquals(1, jdbc.queryForObject("""
				select count(*) from report_analysis where id=? and status='CANCELLED' and finished_at is not null
				and total_score is null and ai_issue_groups is null and total_checks is null
				""", Integer.class, id));
		for (var table : List.of("issue_group", "report_analysis_area_result", "analysis_result_report")) {
			assertEquals(0, jdbc.queryForObject("select count(*) from " + table + " where report_analysis_id=?",
					Integer.class, id));
		}
		assertEquals(6, jdbc.queryForObject("""
				select count(*) from report_analysis_step where report_analysis_id=? and status='SUCCEEDED'
				""", Integer.class, id));
		assertEquals(404, get(detailPath(group), token).statusCode());
		assertEquals(409, get(resultPath(id), token).statusCode());
		assertEquals("ANALYSIS-0026",
				json.readTree(get("/api/v1/analyses/" + id + "/result-report", token).body())
						.required("code")
						.asString());
	}

	@Test
	void reportCompletionAndCancellationCommitOnlyOneOutcome() throws Exception {
		useExampleBody("pdf");
		finished.receive(id, UUID.randomUUID(),
				snapshotWithCards(json.createArrayNode(), AnalysisFinishedSnapshot.Status.SUCCEEDED));
		var generating = CompletableFuture.runAsync(generation::generateNext);
		var response = cancel(id, token);
		generating.get(10, TimeUnit.SECONDS);
		var path = "/api/v1/analyses/" + id + "/result-report";
		if (response.statusCode() == 204) {
			assertEquals(409, get(path, token).statusCode());
			assertEquals(0, jdbc.queryForObject(
					"select count(*) from analysis_result_report where report_analysis_id=?", Integer.class, id));
		} else {
			assertEquals(409, response.statusCode(), response.body());
			assertEquals("ANALYSIS-0004", json.readTree(response.body()).required("code").asString());
			assertEquals("SUCCEEDED", json.readTree(get(path, token).body()).required("status").asString());
		}
	}

	@Test
	void cancelChecksOwnershipVisibilityAndTerminalStatus() throws Exception {
		assertEquals(401, cancel(id, null).statusCode());
		assertEquals(400, cancel(0, token).statusCode());
		assertEquals(404, cancel(Long.MAX_VALUE, token).statusCode());
		var other = createMember();
		try {
			assertEquals(404, cancel(id, tokenFor(other)).statusCode());
		} finally {
			deleteMember(other.getId());
		}
		for (var state : List.of("SUCCEEDED", "FAILED", "PARTIAL_FAILED", "REPORT_GENERATION_FAILED")) {
			jdbc.update("update report_analysis set status=? where id=?", state, id);
			var response = cancel(id, token);
			assertEquals(409, response.statusCode());
			assertEquals("ANALYSIS-0004", json.readTree(response.body()).required("code").asString());
		}
		jdbc.update("update report_analysis set deleted_at=now() where id=?", id);
		assertEquals(404, cancel(id, token).statusCode());
	}

	private HttpResponse<String> cancel(long analysisId, String bearer) throws Exception {
		var request = HttpRequest
				.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/analyses/" + analysisId + "/cancel"));
		if (bearer != null) {
			request.header("Authorization", "Bearer " + bearer);
		}
		return http.send(request.POST(HttpRequest.BodyPublishers.noBody()).build(),
				HttpResponse.BodyHandlers.ofString());
	}

	@Test
	void finishedChecksAreVisibleBeforeAndAfterReportGeneration() throws Exception {
		var end = Instant.now();
		var steps = Arrays.stream(AnalysisStepCode.values())
				.filter(code -> code != AnalysisStepCode.REPORT_GENERATION)
				.map(code -> new StepProgress(code, AnalysisStepStatus.SUCCEEDED, end.minusSeconds(1), end, null, null))
				.toList();
		var areas = Arrays.stream(AnalysisAreaCode.values())
				.map(code -> new AnalysisFinishedSnapshot.AreaResult(code,
						code == AnalysisAreaCode.REGULATION ? BigDecimal.valueOf(5) : BigDecimal.ZERO, null))
				.toList();
		var groups = json.readTree("""
				[{"issues":[{"severity":"HIGH"},{"severity":"LOW"}]},
				 {"issues":[{"severity":"HIGH"},{"severity":"UNDETERMINED"}]}]
				""");
		finished.receive(id, UUID.randomUUID(), new AnalysisFinishedSnapshot(id,
				AnalysisFinishedSnapshot.Status.SUCCEEDED, end, null, null, steps,
				new AnalysisFinishedSnapshot.Result(BigDecimal.valueOf(95), areas, groups,
						new ValidationCoverage(10, 8, 2))));
		var body = result();
		assertEquals(id, body.required("analysisId").asLong());
		assertEquals(report, body.required("reportId").asLong());
		assertEquals("PROCESSING", body.required("status").asString());
		assertEquals(95, body.required("totalScore").asInt());
		assertEquals(List.of("STRUCTURE", "REGULATION", "EXPRESSION", "CONSISTENCY"),
				body.required("areaResults")
						.values()
						.stream()
						.map(area -> area.required("areaCode").asString())
						.toList());
		assertEquals(5, body.at("/areaResults/1/deductionScore").asInt());
		assertEquals(json.readTree("{\"HIGH\":2,\"MEDIUM\":0,\"LOW\":1,\"UNDETERMINED\":1}"),
				body.required("severityCounts"));
		assertEquals(10, body.at("/validationCoverage/totalChecks").asInt());
		assertEquals(8, body.at("/validationCoverage/evaluatedChecks").asInt());
		assertEquals(2, body.at("/validationCoverage/undeterminedChecks").asInt());
		assertEquals(80, body.at("/validationCoverage/coverageRate").asDouble());
		assertEquals("PROCESSING", body.at("/reportGeneration/status").asString());
		assertTrue(body.at("/reportGeneration/href").isNull());
		generation.generateNext();
		var generated = result();
		assertEquals("SUCCEEDED", generated.at("/reportGeneration/status").asString());
		assertTrue(generated.at("/reportGeneration/resultReportId").asLong() > 0);
		assertEquals("/api/v1/analyses/" + id + "/result-report", generated.at("/reportGeneration/href").asString());
	}

	@ParameterizedTest
	@ValueSource(strings = {"PARTIAL_FAILED", "FAILED"})
	void partialResultsExposeFailedAndSkippedAreasAndUnknownCoverage(String status) throws Exception {
		storeResult(status, "[]");
		jdbc.update("update report_analysis set failure_code='CHECK_FAILED', failure_reason='검사 중단' where id=?", id);
		jdbc.update("update report_analysis_step set status='SKIPPED' where report_analysis_id=?", id);
		jdbc.update("""
				update report_analysis_step set status='FAILED',failure_reason='규정 조회 실패',failure_code='LOOKUP_FAILED'
				where report_analysis_id=? and step_code='REGULATION'
				""", id);
		jdbc.update(
				"update report_analysis_step set status='SUCCEEDED' where report_analysis_id=? and step_code='STRUCTURE'",
				id);
		jdbc.update(
				"insert into report_analysis_area_result(report_analysis_id,area_code,deduction_score) values (?,'STRUCTURE',0)",
				id);
		var body = result();
		assertEquals(status, body.required("status").asString());
		assertEquals("검사 중단", body.required("failureReason").asString());
		assertTrue(body.required("totalScore").isNull());
		assertEquals("SUCCEEDED", body.at("/areaResults/0/status").asString());
		assertTrue(body.at("/areaResults/0/deductionScore").isNumber());
		assertEquals("FAILED", body.at("/areaResults/1/status").asString());
		assertEquals("규정 조회 실패", body.at("/areaResults/1/failureReason").asString());
		assertEquals("SKIPPED", body.at("/areaResults/2/status").asString());
		assertTrue(body.at("/areaResults/2/deductionScore").isNull());
		assertEquals("SKIPPED", body.at("/reportGeneration/status").asString());
		assertTrue(body.required("validationCoverage").isNull());
		assertEquals(json.readTree("{\"HIGH\":0,\"MEDIUM\":0,\"LOW\":0,\"UNDETERMINED\":0}"),
				body.required("severityCounts"));
	}

	@ParameterizedTest
	@ValueSource(strings = {"PARTIAL_FAILED", "FAILED"})
	void severityCountsOnlyIncludeCompletedAreasLikeTheCardList(String status) throws Exception {
		storeResult(status, """
				[{"issues":[{"areaCode":"STRUCTURE","severity":"LOW"},{"areaCode":"REGULATION","severity":"HIGH"}]},
				 {"issues":[{"areaCode":"REGULATION","severity":"MEDIUM"}]}]
				""");
		jdbc.update("update report_analysis set failure_code='CHECK_FAILED', failure_reason='검사 중단' where id=?", id);
		jdbc.update("update report_analysis_step set status='SKIPPED' where report_analysis_id=?", id);
		jdbc.update(
				"update report_analysis_step set status='FAILED' where report_analysis_id=? and step_code='REGULATION'",
				id);
		jdbc.update(
				"update report_analysis_step set status='SUCCEEDED' where report_analysis_id=? and step_code='STRUCTURE'",
				id);
		assertEquals(json.readTree("{\"HIGH\":0,\"MEDIUM\":0,\"LOW\":1,\"UNDETERMINED\":0}"),
				result().required("severityCounts"));
		storeResult(status, "[{\"issues\":[{\"severity\":\"HIGH\"}]}]");
		assertTrue(result().required("severityCounts").isNull());
	}

	@ParameterizedTest
	@ValueSource(
		strings = {"[{\"futureField\":1}]", "[{\"issues\":[{\"severity\":\"HIGH\"},{\"severity\":\"OTHER\"}]}]"})
	void reportFailureKeepsScoreAndDistinguishesLegacyCountsAndZeroCoverage(String groups) throws Exception {
		storeResult("REPORT_GENERATION_FAILED", groups);
		jdbc.update("""
				update report_analysis set total_score=95,total_checks=0,evaluated_checks=0,undetermined_checks=0
				where id=?
				""", id);
		jdbc.update(
				"update report_analysis_step set status='FAILED' where report_analysis_id=? and step_code='REPORT_GENERATION'",
				id);
		var body = result();
		assertEquals(95, body.required("totalScore").asInt());
		assertTrue(body.required("severityCounts").isNull());
		assertEquals(0, body.required("validationCoverage").required("totalChecks").asInt());
		assertTrue(body.at("/validationCoverage/coverageRate").isNull());
		assertEquals("FAILED", body.at("/reportGeneration/status").asString());
		assertTrue(body.at("/reportGeneration/href").isNull());
	}

	@Test
	void roundsTheCoverageRateAndKeepsActualZeroPercent() throws Exception {
		storeResult("PARTIAL_FAILED", "[]");
		jdbc.update("update report_analysis set total_checks=3,evaluated_checks=2,undetermined_checks=1 where id=?",
				id);
		assertEquals(66.67, result().at("/validationCoverage/coverageRate").asDouble());
		jdbc.update("update report_analysis set evaluated_checks=0,undetermined_checks=3 where id=?", id);
		var rate = result().at("/validationCoverage/coverageRate");
		assertTrue(rate.isNumber());
		assertEquals(0.0, rate.asDouble());
	}

	@Test
	void rejectsUnavailableHiddenAndUnauthenticatedResults() throws Exception {
		String path = resultPath(id);
		assertEquals(401, get(path, null).statusCode());
		assertEquals(400, get(resultPath(0), token).statusCode());
		assertEquals(404, get(resultPath(Long.MAX_VALUE), token).statusCode());
		for (var status : List.of("PENDING", "PROCESSING", "FAILED", "CANCELLED")) {
			jdbc.update("update report_analysis set status=? where id=?", status, id);
			var unavailable = get(path, token);
			assertEquals(409, unavailable.statusCode(), status);
			assertEquals("ANALYSIS-0025", json.readTree(unavailable.body()).required("code").asString());
		}
		storeResult("PARTIAL_FAILED", "[]");
		var other = createMember();
		try {
			assertEquals(404, get(path, tokenFor(other)).statusCode());
		} finally {
			deleteMember(other.getId());
		}
		jdbc.update("update report_analysis set deleted_at=now() where id=?", id);
		assertEquals(404, get(path, token).statusCode());
		jdbc.update("update report_analysis set deleted_at=null where id=?", id);
		jdbc.update("update report set deleted_at=now() where id=?", report);
		assertEquals(404, get(path, token).statusCode());
	}

	@Test
	void cardsKeepTheirIdsAcrossRecoveryAndCallbackAndFollowDocumentOrder() throws Exception {
		useExampleBody("pdf");
		var groups = json.createArrayNode();
		groups.add(card("SENTENCE", 10, "표 확인", "LOW", "EXPRESSION"));
		var sentence = card("SENTENCE", 6, "근거 확인", "UNDETERMINED", "REGULATION");
		((ArrayNode)sentence.get("issues")).addObject().put("severity", "HIGH").put("areaCode", "EXPRESSION");
		groups.add(sentence);
		groups.add(card("DOCUMENT", 0, "문서 구조", "MEDIUM", "STRUCTURE"));
		groups.add(card("SECTION", 3, "제목 확인", "LOW", "STRUCTURE"));
		groups.add(card("SENTENCE", 5, "첫 문장", "MEDIUM", "REGULATION"));
		groups.add(card("DOCUMENT", 0, "문서 일관성", "LOW", "CONSISTENCY"));
		groups.add(card("PARAGRAPH", 4, "문단 확인", "LOW", "EXPRESSION"));

		var snapshot = snapshotWithCards(groups, AnalysisFinishedSnapshot.Status.SUCCEEDED);
		dispatch.enqueue(id);
		var now = Instant.now().plusSeconds(1);
		var job = dispatch.claim(now, now.plusSeconds(30)).orElseThrow();
		assertEquals(id, job.analysisId());
		recovery.restoreFinished(job, snapshot);
		var response = cards();
		assertEquals(id, response.required("analysisId").asLong());
		var rows = response.required("issueGroups");
		assertEquals(List.of("문서 구조", "문서 일관성", "제목 확인", "문단 확인", "첫 문장", "근거 확인", "표 확인"),
				rows.values().stream().map(row -> row.required("summary").asString()).toList());
		assertEquals(7L, rows.values().stream().map(row -> row.required("groupId").asLong()).distinct().count());
		assertTrue(rows.at("/0/sourceLocation").isNull());
		assertTrue(rows.at("/0/pdfHighlights").isEmpty());
		assertEquals(targetId(1), rows.at("/2/sourceLocation/blockId").asString());
		assertEquals(targetId(4), rows.at("/3/sourceLocation/targetId").asString());
		assertTrue(rows.at("/3/sourceLocation/start").isNull());
		assertEquals(targetId(6), rows.at("/5/sourceLocation/targetId").asString());
		assertEquals(10, rows.at("/5/sourceLocation/start").asInt());
		assertEquals(23, rows.at("/5/sourceLocation/end").asInt());
		assertEquals("HIGH", rows.at("/5/representativeSeverity").asString());
		assertEquals(json.readTree("[\"HIGH\",\"UNDETERMINED\"]"), rows.at("/5/severities"));
		assertEquals(json.readTree("[\"REGULATION\",\"EXPRESSION\"]"), rows.at("/5/areaCodes"));
		var highlight = rows.at("/5/pdfHighlights/0");
		assertEquals("UNROTATED_PDF_POINTS", highlight.required("coordinateSystem").asString());
		assertEquals(1, highlight.required("page").asInt());
		assertEquals(List.of(50.0, 80.0, 500.0, 130.0),
				highlight.required("bbox").values().stream().map(JsonNode::asDouble).toList());
		assertEquals("block", highlight.required("precision").asString());
		assertEquals(targetId(9), rows.at("/6/sourceLocation/cellId").asString());
		assertEquals("cell", rows.at("/6/pdfHighlights/0/precision").asString());

		recovery.restoreFinished(job, snapshot);
		var eventId = UUID.randomUUID();
		finished.receive(id, eventId, snapshot);
		finished.receive(id, eventId, snapshot);
		jdbc.update("update report_analysis set status='REPORT_GENERATION_FAILED' where id=?", id);
		assertEquals(response, cards());
		assertEquals(7,
				jdbc.queryForObject("select count(*) from issue_group where report_analysis_id=?", Integer.class, id));
	}

	@ParameterizedTest
	@ValueSource(strings = {"PARTIAL_FAILED", "FAILED"})
	void onlyCompletedAreasContributeToCardsAndTextKeepsCodePointLocations(String status) throws Exception {
		useExampleBody("direct-input");
		var groups = json.createArrayNode();
		var mixed = card("SENTENCE", 32, "구조 확인", "HIGH", "REGULATION");
		((ArrayNode)mixed.get("issues")).addObject().put("severity", "LOW").put("areaCode", "STRUCTURE");
		groups.add(mixed);
		groups.add(card("DOCUMENT", 0, "누락된 영역", "MEDIUM", "EXPRESSION"));
		groups.add(card("SENTENCE", 30, "앞 문장", "LOW", "STRUCTURE"));
		finished.receive(id, UUID.randomUUID(),
				startedButFailed(snapshotWithCards(groups, AnalysisFinishedSnapshot.Status.valueOf(status))));
		var rows = cards().required("issueGroups");
		assertEquals(2, rows.size());
		assertEquals(targetId(30), rows.at("/0/sourceLocation/targetId").asString());
		assertEquals("구조 확인", rows.at("/1/summary").asString());
		assertEquals("LOW", rows.at("/1/representativeSeverity").asString());
		assertEquals(json.readTree("[\"STRUCTURE\"]"), rows.at("/1/areaCodes"));
		assertEquals(3, rows.at("/1/sourceLocation/end").asInt());
		assertTrue(rows.at("/1/pdfHighlights").isArray());
		assertTrue(rows.at("/1/pdfHighlights").isEmpty());
	}

	@ParameterizedTest
	@ValueSource(ints = {4, 999})
	void rejectsWrongTypeAndUnknownTargetAndAllowsCorrectedRedelivery(int badTarget) throws Exception {
		useExampleBody("pdf");
		var groups = json.createArrayNode();
		groups.add(card("DOCUMENT", 0, "전체", "LOW", "STRUCTURE"));
		groups.add(card("SENTENCE", badTarget, "확인", "HIGH", "EXPRESSION"));
		var eventId = UUID.randomUUID();
		assertThrows(AnalysisException.class, () -> finished.receive(id, eventId,
				snapshotWithCards(groups, AnalysisFinishedSnapshot.Status.SUCCEEDED)));
		assertEquals(0,
				jdbc.queryForObject("select count(*) from issue_group where report_analysis_id=?", Integer.class, id));
		assertEquals(409, get(cardsPath(), token).statusCode());
		groups.set(1, card("SENTENCE", 6, "확인", "HIGH", "EXPRESSION"));
		finished.receive(id, eventId, snapshotWithCards(groups, AnalysisFinishedSnapshot.Status.SUCCEEDED));
		assertEquals(2, cards().required("issueGroups").size());
	}

	@ParameterizedTest
	@CsvSource({"SENTENCE,6", "PARAGRAPH,4", "SECTION,3"})
	void rejectsASecondCardForTheSameTargetAndAllowsCorrectedRedelivery(String scope, int target) throws Exception {
		useExampleBody("pdf");
		var groups = json.createArrayNode();
		groups.add(card(scope, target, "근거 확인", "UNDETERMINED", "REGULATION"));
		groups.add(card(scope, target, "표현 확인", "HIGH", "EXPRESSION"));
		var eventId = UUID.randomUUID();
		var failure = assertThrows(AnalysisException.class, () -> finished.receive(id, eventId,
				snapshotWithCards(groups, AnalysisFinishedSnapshot.Status.SUCCEEDED)));
		assertEquals(AnalysisErrorCode.INVALID_FINISHED_SNAPSHOT, failure.getBaseErrorCode());
		assertEquals(0,
				jdbc.queryForObject("select count(*) from issue_group where report_analysis_id=?", Integer.class, id));
		var corrected = groups.deepCopy();
		corrected.remove(1);
		((ArrayNode)corrected.at("/0/issues")).addObject().put("severity", "HIGH").put("areaCode", "EXPRESSION");
		finished.receive(id, eventId, snapshotWithCards(corrected, AnalysisFinishedSnapshot.Status.SUCCEEDED));
		assertEquals(json.readTree("[\"HIGH\",\"UNDETERMINED\"]"), cards().at("/issueGroups/0/severities"));
		// 이미 저장된 결과에 같은 위치의 카드가 둘이면 목록을 구성하지 않는다.
		storeResult("SUCCEEDED", groups.toString());
		var stored = get(cardsPath(), token);
		assertEquals(409, stored.statusCode());
		assertEquals("ISSUE-0010", json.readTree(stored.body()).required("code").asString());
	}

	@Test
	void cardsDistinguishHiddenUnavailableLegacyAndEmptyResults() throws Exception {
		assertEquals(401, get(cardsPath(), null).statusCode());
		assertEquals(409, get(cardsPath(), token).statusCode());
		var other = createMember();
		try {
			assertEquals(404, get(cardsPath(), tokenFor(other)).statusCode());
		} finally {
			deleteMember(other.getId());
		}
		storeResult("SUCCEEDED", "[{\"futureField\":true}]");
		var legacy = get(cardsPath(), token);
		assertEquals(409, legacy.statusCode());
		assertEquals("ISSUE-0010", json.readTree(legacy.body()).required("code").asString());
		storeResult("SUCCEEDED", "[]");
		assertEquals(json.createArrayNode(), cards().required("issueGroups"));
		jdbc.update("update report set deleted_at=now() where id=?", report);
		assertEquals(404, get(cardsPath(), token).statusCode());
	}

	private String cardsPath() {
		return "/api/v1/analyses/" + id + "/issue-groups";
	}

	private ArrayNode detailedCards() throws Exception {
		var path = Path.of("packages/contracts/analysis-dispatch/1.0.0/openapi.json");
		var examples = (ArrayNode)json.readTree(Files.readString(path))
				.at("/components/schemas/IssueDetailGroupInput/examples");
		((ObjectNode)examples.get(0)).put("targetId", targetId(5));
		((ObjectNode)examples.get(1)).put("targetId", targetId(6));
		return examples;
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void persistsContractDetailsOnceFromRecoveryOrCallback(boolean recoveryFirst) throws Exception {
		useExampleBody("pdf");
		// 두 번째 카드는 한 문장의 두 이슈를 담는다. 재전송과 복구가 겹쳐도 카드와 이슈는 한 번만 저장한다.
		var groups = detailedCards();
		var snapshot = snapshotWithCards(groups, AnalysisFinishedSnapshot.Status.SUCCEEDED);
		var event = UUID.randomUUID();
		dispatch.enqueue(id);
		var now = Instant.now().plusSeconds(1);
		var job = dispatch.claim(now, now.plusSeconds(30)).orElseThrow();
		assertEquals(id, job.analysisId());
		if (recoveryFirst) {
			recovery.restoreFinished(job, snapshot);
		}
		finished.receive(id, event, snapshot);
		recovery.restoreFinished(job, snapshot);
		finished.receive(id, event, snapshot);
		finished.receive(id, UUID.randomUUID(), snapshot);

		var cards = cards().required("issueGroups");
		assertEquals(2, cards.size());
		var issues = jdbc.queryForList(
				"""
						select i.issue_group_id, a.area_code, i.severity, i.title, i.reason, i.review_guidance,
						       e.evidence_type, e.source_title, e.source_locator, e.quoted_text, e.source_url
						from issue i join issue_group g on g.id=i.issue_group_id
						join report_analysis_area_result a on a.id=i.analysis_area_result_id and a.report_analysis_id=g.report_analysis_id
						left join issue_evidence e on e.issue_id=i.id
						where g.report_analysis_id=? order by g.source_index, i.id
						""",
				id);
		var expectedIssues = new ArrayList<JsonNode>();
		var expectedGroups = new ArrayList<Long>();
		for (int g = 0; g < groups.size(); g++) {
			for (var issue : groups.get(g).required("issues")) {
				expectedIssues.add(issue);
				expectedGroups.add(cards.get(g).required("groupId").asLong());
			}
		}
		assertEquals(3, issues.size());
		for (int i = 0; i < expectedIssues.size(); i++) {
			var expected = expectedIssues.get(i);
			var stored = issues.get(i);
			assertEquals(expectedGroups.get(i), stored.get("issue_group_id"));
			assertEquals(expected.required("areaCode").asString(), stored.get("area_code"));
			assertEquals(expected.required("severity").asString(), stored.get("severity"));
			assertEquals(expected.required("title").asString(), stored.get("title"));
			assertEquals(expected.required("reason").asString(), stored.get("reason"));
			assertEquals(expected.required("reviewGuidance").asString(null), stored.get("review_guidance"));
			var evidence = expected.at("/evidences/0");
			assertEquals(evidence.path("evidenceType").asString(null), stored.get("evidence_type"));
			assertEquals(evidence.path("sourceTitle").asString(null), stored.get("source_title"));
			assertEquals(evidence.path("sourceLocator").asString(null), stored.get("source_locator"));
			assertEquals(evidence.path("quotedText").asString(null), stored.get("quoted_text"));
			assertEquals(evidence.path("sourceUrl").asString(null), stored.get("source_url"));
		}
		var suggestions = jdbc.queryForList("""
				select s.issue_group_id, s.generation_type, s.changes::text
				from issue_suggestion s join issue_group g on g.id=s.issue_group_id
				where g.report_analysis_id=? order by g.source_index
				""", id);
		assertEquals(2, suggestions.size());
		for (int i = 0; i < suggestions.size(); i++) {
			var expected = groups.get(i).required("suggestion");
			var stored = suggestions.get(i);
			assertEquals(cards.get(i).required("groupId").asLong(), stored.get("issue_group_id"));
			assertEquals(expected.required("generationType").asString(), stored.get("generation_type"));
			assertEquals(expected.required("changes"), json.readTree((String)stored.get("changes")));
		}
	}

	@Test
	void storesPartialDetailsWithNullSuggestionAndNoScoreForAnOmittedAreaResult() throws Exception {
		useExampleBody("pdf");
		var groups = detailedCards();
		var first = (ObjectNode)groups.get(0);
		first.putNull("suggestion");
		((ObjectNode)first.at("/issues/0")).put("areaCode", "STRUCTURE");
		// 두 번째 카드는 시작하지 않은 검사 영역의 이슈라 부분 결과에 담을 수 없다.
		((ArrayNode)groups).remove(1);
		var partial = snapshotWithCards(groups, AnalysisFinishedSnapshot.Status.PARTIAL_FAILED);
		finished.receive(id, UUID.randomUUID(), new AnalysisFinishedSnapshot(id, partial.status(), partial.finishedAt(),
				partial.failureCode(), partial.failureReason(), partial.steps(),
				new AnalysisFinishedSnapshot.Result(null, List.of(), groups, null)));
		var stored = jdbc.queryForList("""
				select a.area_code, a.deduction_score, i.title from issue i
				join report_analysis_area_result a on a.id=i.analysis_area_result_id where a.report_analysis_id=?
				""", id);
		assertEquals(1, stored.size());
		assertEquals("STRUCTURE", stored.getFirst().get("area_code"));
		assertNull(stored.getFirst().get("deduction_score"));
		assertEquals(first.at("/issues/0/title").asString(), stored.getFirst().get("title"));
		assertEquals(0, jdbc.queryForObject(
				"select count(*) from issue_suggestion s join issue_group g on g.id=s.issue_group_id where g.report_analysis_id=?",
				Integer.class, id));
		assertEquals(1, cards().required("issueGroups").size());
	}

	@Test
	void rejectsIssuesFromAreasThatNeverStarted() throws Exception {
		useExampleBody("pdf");
		var groups = detailedCards();
		((ObjectNode)groups.get(0)).putNull("suggestion");
		((ObjectNode)groups.at("/0/issues/0")).put("areaCode", "REGULATION");
		var event = UUID.randomUUID();
		var failure = assertThrows(AnalysisException.class, () -> finished.receive(id, event,
				snapshotWithCards(groups, AnalysisFinishedSnapshot.Status.PARTIAL_FAILED)));
		assertEquals(AnalysisErrorCode.INVALID_FINISHED_SNAPSHOT, failure.getBaseErrorCode());
		assertEquals(0,
				jdbc.queryForObject("select count(*) from issue_group where report_analysis_id=?", Integer.class, id));
		assertNull(jdbc.queryForObject("select ai_finished_at from report_analysis where id=?",
				java.sql.Timestamp.class, id));
	}

	@ParameterizedTest
	@ValueSource(strings = {"missingGuidance", "missingLink", "relativeLink", "emptyReason", "badEvidenceType",
		"twoReplacements", "unknownGeneration", "nonSentenceSuggestion", "mixedFormats", "duplicateSentence"})
	void invalidDetailRollsBackAndTheSameEventCanBeCorrected(String error) throws Exception {
		useExampleBody("pdf");
		var valid = detailedCards();
		var groups = valid.deepCopy();
		var mixed = (ObjectNode)groups.get(1);
		var evidence = (ObjectNode)mixed.at("/issues/0/evidences/0");
		switch (error) {
			case "missingGuidance" -> ((ObjectNode)mixed.at("/issues/1")).putNull("reviewGuidance");
			case "missingLink" -> evidence.remove("sourceUrl");
			case "relativeLink" -> evidence.put("sourceUrl", "/source");
			case "emptyReason" -> ((ObjectNode)mixed.at("/issues/0")).put("reason", " ");
			case "badEvidenceType" -> evidence.put("evidenceType", "UNKNOWN");
			case "twoReplacements" ->
				((ArrayNode)mixed.at("/suggestion/changes")).addObject().put("replacement", "다른 문장");
			case "unknownGeneration" -> ((ObjectNode)mixed.get("suggestion")).put("generationType", "UNKNOWN");
			case "nonSentenceSuggestion" -> mixed.put("scope", "DOCUMENT").putNull("targetId");
			case "mixedFormats" -> mixed.remove("suggestion");
			case "duplicateSentence" -> mixed.put("targetId", targetId(5));
			default -> throw new AssertionError(error);
		}
		var event = UUID.randomUUID();
		var failure = assertThrows(AnalysisException.class, () -> finished.receive(id, event,
				snapshotWithCards(groups, AnalysisFinishedSnapshot.Status.SUCCEEDED)));
		assertEquals(AnalysisErrorCode.INVALID_FINISHED_SNAPSHOT, failure.getBaseErrorCode());
		assertEquals(0,
				jdbc.queryForObject("select count(*) from issue_group where report_analysis_id=?", Integer.class, id));
		assertEquals(0, jdbc.queryForObject(
				"select count(*) from report_analysis_area_result where report_analysis_id=?", Integer.class, id));
		assertNull(jdbc.queryForObject("select ai_finished_at from report_analysis where id=?",
				java.sql.Timestamp.class, id));
		finished.receive(id, event, snapshotWithCards(valid, AnalysisFinishedSnapshot.Status.SUCCEEDED));
		assertEquals(2, cards().required("issueGroups").size());
	}

	@Test
	void detailUsesListIdAndFrozenTextWithPerIssueEvidenceAndOneSuggestion() throws Exception {
		useExampleBody("pdf");
		var groups = detailedCards();
		finished.receive(id, UUID.randomUUID(), snapshotWithCards(groups, AnalysisFinishedSnapshot.Status.SUCCEEDED));
		var rows = cards().required("issueGroups");
		assertEquals(2, rows.size());
		for (int index = 0; index < rows.size(); index++) {
			var row = rows.get(index);
			var detail = detail(row);
			assertEquals(row.required("groupId"), detail.required("groupId"));
			assertEquals(id, detail.required("analysisId").asLong());
			assertEquals(row.required("scope"), detail.required("scope"));
			assertEquals(row.required("sourceLocation"), detail.required("sourceLocation"));
			assertEquals(row.required("pdfHighlights"), detail.required("pdfHighlights"));
			assertEquals(index == 0 ? "교육을 실시했다." : "만족도 조사를 진행했다.", detail.required("originalText").asString());
			assertEquals(groups.get(index).required("suggestion"), detail.required("suggestion"));
			var findings = detail.required("issues");
			assertEquals(index + 1, findings.size());
			for (int i = 0; i < findings.size(); i++) {
				var finding = ((ObjectNode)findings.get(i)).deepCopy();
				assertTrue(finding.required("issueId").asLong() > 0);
				finding.remove("issueId");
				assertEquals(groups.get(index).at("/issues/" + i), finding);
			}
			assertEquals(detail, detail(row));
		}
		jdbc.update("update report_analysis set status='REPORT_GENERATION_FAILED' where id=?", id);
		assertEquals(2, detail(rows.get(1)).required("issues").size());
	}

	@ParameterizedTest
	@ValueSource(strings = {"PARTIAL_FAILED", "FAILED"})
	void detailHidesIncompleteFindingsAndTheirSharedSuggestion(String status) throws Exception {
		useExampleBody("pdf");
		var groups = detailedCards();
		((ObjectNode)groups.at("/1/issues/0")).put("areaCode", "STRUCTURE");
		var completeCard = ((ObjectNode)groups.get(0)).deepCopy();
		completeCard.put("targetId", targetId(10));
		((ObjectNode)completeCard.at("/issues/0")).put("areaCode", "STRUCTURE");
		groups.add(completeCard);
		finished.receive(id, UUID.randomUUID(),
				startedButFailed(snapshotWithCards(groups, AnalysisFinishedSnapshot.Status.valueOf(status))));
		var rows = cards().required("issueGroups");
		assertEquals(2, rows.size());
		var mixed = detail(rows.get(0));
		assertEquals(1, mixed.required("issues").size());
		assertEquals("STRUCTURE", mixed.at("/issues/0/areaCode").asString());
		assertTrue(mixed.required("suggestion").isNull());
		var complete = detail(rows.get(1));
		assertEquals(completeCard.required("suggestion"), complete.required("suggestion"));
		assertEquals("사업명", complete.required("originalText").asString());
		assertEquals(targetId(9), complete.at("/sourceLocation/cellId").asString());
		assertEquals("cell", complete.at("/pdfHighlights/0/precision").asString());
		long hidden = jdbc.queryForObject("select id from issue_group where report_analysis_id=? and source_index=0",
				Long.class, id);
		assertEquals(404, get(detailPath(hidden), token).statusCode());
	}

	@Test
	void detailHandlesDocumentSectionParagraphAndUnicodeTextWithoutPdf() throws Exception {
		useExampleBody("direct-input");
		var groups = json.createArrayNode();
		var template = (ObjectNode)detailedCards().get(0);
		for (var scope : List.of("DOCUMENT", "SECTION", "PARAGRAPH", "SENTENCE")) {
			var card = template.deepCopy();
			card.put("scope", scope);
			card.put("targetId", switch (scope) {
				case "SECTION" -> targetId(27);
				case "PARAGRAPH" -> targetId(28);
				case "SENTENCE" -> targetId(32);
				default -> (String)null;
			});
			card.putNull("suggestion");
			groups.add(card);
		}
		finished.receive(id, UUID.randomUUID(), snapshotWithCards(groups, AnalysisFinishedSnapshot.Status.SUCCEEDED));
		var rows = cards().required("issueGroups");
		var texts = Arrays.asList(null, "추진 계획", "교육 완료.  조사 예정.", "가😀나");
		assertEquals(texts.size(), rows.size());
		for (int i = 0; i < rows.size(); i++) {
			var card = detail(rows.get(i));
			assertEquals(texts.get(i), card.required("originalText").asString(null));
			assertEquals(rows.get(i).required("sourceLocation"), card.required("sourceLocation"));
			assertTrue(card.required("pdfHighlights").isEmpty());
			assertTrue(card.required("suggestion").isNull());
		}
		assertEquals(3, detail(rows.get(3)).at("/sourceLocation/end").asInt());

		jdbc.update("update report_content set content='{}' where id=?", content);
		var missing = get(detailPath(rows.get(3).required("groupId").asLong()), token);
		assertEquals(409, missing.statusCode(), missing.body());
		assertEquals("ISSUE-0013", json.readTree(missing.body()).required("code").asString());
		assertTrue(detail(rows.get(0)).required("originalText").isNull());
	}

	@Test
	void detailRestrictsAccessAndDistinguishesUnavailableLegacyData() throws Exception {
		useExampleBody("pdf");
		var groups = json.createArrayNode().add(card("SENTENCE", 5, "확인", "LOW", "EXPRESSION"));
		finished.receive(id, UUID.randomUUID(), snapshotWithCards(groups, AnalysisFinishedSnapshot.Status.SUCCEEDED));
		var path = detailPath(cards().at("/issueGroups/0/groupId").asLong());
		var legacy = get(path, token);
		assertEquals(409, legacy.statusCode());
		assertEquals("ISSUE-0012", json.readTree(legacy.body()).required("code").asString());
		assertEquals(401, get(path, null).statusCode());
		assertEquals(400, get(detailPath(0), token).statusCode());
		assertEquals(404, get(detailPath(Long.MAX_VALUE), token).statusCode());
		var other = createMember();
		try {
			assertEquals(404, get(path, tokenFor(other)).statusCode());
		} finally {
			deleteMember(other.getId());
		}
		jdbc.update("update report_analysis set status='SUCCEEDED',finished_at=now(),deleted_at=now() where id=?", id);
		assertEquals(404, get(path, token).statusCode());
		jdbc.update("update report_analysis set deleted_at=null where id=?", id);
		jdbc.update("update report set intake_cancelled_at=now() where id=?", report);
		assertEquals(404, get(path, token).statusCode());
		jdbc.update("update report set intake_cancelled_at=null,deleted_at=now() where id=?", report);
		assertEquals(404, get(path, token).statusCode());
	}

	private static String detailPath(long groupId) {
		return "/api/v1/issue-groups/" + groupId;
	}

	private JsonNode detail(JsonNode row) throws Exception {
		var response = get(detailPath(row.required("groupId").asLong()), token);
		assertEquals(200, response.statusCode(), response.body());
		return json.readTree(response.body());
	}

	private JsonNode cards() throws Exception {
		var response = get(cardsPath(), token);
		assertEquals(200, response.statusCode(), response.body());
		return json.readTree(response.body());
	}

	private void useExampleBody(String name) throws Exception {
		var path = Path.of("packages/contracts/report-content/1.0.0/examples", name + ".example.json");
		jdbc.update("update report_content set content=?::jsonb where id=?", Files.readString(path), content);
	}

	private static String targetId(int number) {
		return "10000000-0000-4000-8000-%012d".formatted(number);
	}

	private JsonNode card(String scope, int target, String summary, String severity, String area) {
		var card = json.createObjectNode();
		card.put("scope", scope);
		card.put("targetId", target == 0 ? null : targetId(target));
		card.put("summary", summary);
		card.putArray("issues").addObject().put("severity", severity).put("areaCode", area);
		return card;
	}

	// 시작하지 않은 영역의 이슈는 거절되므로, 건너뛴 검사 영역을 시작 후 실패한 상태로 바꾼다.
	private static AnalysisFinishedSnapshot startedButFailed(AnalysisFinishedSnapshot snapshot) {
		var end = snapshot.finishedAt();
		var steps = snapshot.steps()
				.stream()
				.map(step -> step.status() == AnalysisStepStatus.SKIPPED
						? new StepProgress(step.stepCode(), AnalysisStepStatus.FAILED, end.minusSeconds(1), end,
								"LOOKUP_FAILED", "규정 조회 실패")
						: step)
				.toList();
		return new AnalysisFinishedSnapshot(snapshot.analysisId(), snapshot.status(), end, snapshot.failureCode(),
				snapshot.failureReason(), steps, snapshot.result());
	}

	private AnalysisFinishedSnapshot snapshotWithCards(JsonNode groups, AnalysisFinishedSnapshot.Status status) {
		var end = Instant.now();
		boolean success = status == AnalysisFinishedSnapshot.Status.SUCCEEDED;
		var steps = Arrays.stream(AnalysisStepCode.values())
				.filter(code -> code != AnalysisStepCode.REPORT_GENERATION)
				.map(code -> success || code == AnalysisStepCode.STRUCTURE
						? new StepProgress(code, AnalysisStepStatus.SUCCEEDED, end.minusSeconds(1), end, null, null)
						: new StepProgress(code, AnalysisStepStatus.SKIPPED, null, end, null, null))
				.toList();
		var areas = Arrays.stream(AnalysisAreaCode.values())
				.filter(area -> success || area == AnalysisAreaCode.STRUCTURE)
				.map(area -> new AnalysisFinishedSnapshot.AreaResult(area, BigDecimal.ZERO, null))
				.toList();
		return new AnalysisFinishedSnapshot(id, status, end, success ? null : "CHECK_FAILED", success ? null : "검사 중단",
				steps,
				new AnalysisFinishedSnapshot.Result(success ? BigDecimal.valueOf(100) : null, areas, groups, null));
	}

	@Test
	void opensGeneratedReportFromResultLinkWithTheSameCardsInDocumentOrder() throws Exception {
		useExampleBody("pdf");
		var examples = detailedCards();
		var reversed = json.createArrayNode().add(examples.get(1)).add(examples.get(0));
		var snapshot = snapshotWithCards(reversed, AnalysisFinishedSnapshot.Status.SUCCEEDED);
		String path = "/api/v1/analyses/" + id + "/result-report";
		assertReportWaiting(path, "PENDING");
		finished.receive(id, UUID.randomUUID(), snapshot);
		assertReportWaiting(path, "PROCESSING");
		generation.generateNext();

		var aggregate = result();
		var href = aggregate.at("/reportGeneration/href").asString();
		var response = get(href, token);
		assertEquals(200, response.statusCode(), response.body());
		var envelope = json.readTree(response.body());
		assertEquals(id, envelope.required("analysisId").asLong());
		assertEquals("SUCCEEDED", envelope.required("status").asString());
		assertTrue(envelope.required("failure").isNull());
		var body = envelope.required("report");
		assertEquals(aggregate.at("/reportGeneration/resultReportId"), body.required("resultReportId"));
		assertEquals("종합 점수 100.00점, 지적 묶음 2건.", body.required("summary").asString());
		assertEquals(aggregate.required("totalScore"), body.required("totalScore"));
		assertEquals(aggregate.required("areaResults"), body.required("areaResults"));
		assertTrue(body.required("validationCoverage").isNull());
		assertEquals("rules", body.required("rulesetVersion").asString());
		assertEquals("prompt", body.required("promptVersion").asString());
		assertEquals(
				jdbc.queryForObject("select ai_finished_at from report_analysis where id=?", java.sql.Timestamp.class,
						id).toInstant(),
				Instant.parse(body.required("analyzedAt").asString()));
		assertEquals(
				jdbc.queryForObject("select generated_at from analysis_result_report where report_analysis_id=?",
						java.sql.Timestamp.class, id).toInstant(),
				Instant.parse(body.required("generatedAt").asString()));

		var groups = body.required("issueGroups");
		assertEquals(2, groups.size());
		var listed = cards().required("issueGroups");
		for (int i = 0; i < groups.size(); i++) {
			assertEquals(detail(listed.get(i)), groups.get(i));
		}
		assertEquals(examples.at("/0/suggestion"), groups.at("/0/suggestion"));
		assertEquals("교육을 실시했다.", groups.at("/0/originalText").asString());
		assertEquals(examples.at("/1/issues/1/reason"), groups.at("/1/issues/1/reason"));
		assertEquals(json.createArrayNode(), groups.at("/1/issues/1/evidences"));
		assertEquals(envelope, json.readTree(get(href, token).body()));
	}

	@Test
	void retryRegeneratesOnlyTheReportAndKeepsResultsAndVersions() throws Exception {
		useExampleBody("pdf");
		finished.receive(id, UUID.randomUUID(),
				snapshotWithCards(detailedCards(), AnalysisFinishedSnapshot.Status.SUCCEEDED));
		var before = result();
		var firstCard = detail(cards().required("issueGroups").get(0));
		var aiFinishedAt = jdbc
				.queryForObject("select ai_finished_at from report_analysis where id=?", java.sql.Timestamp.class, id)
				.toInstant();
		jdbc.update("""
				update report_analysis set status='REPORT_GENERATION_FAILED', failure_code='SAVE_FAILED',
					failure_reason='저장 실패', finished_at=now() where id=?
				""", id);
		jdbc.update(
				"""
						update report_analysis_step set status='FAILED', retry_count=1, failure_code='SAVE_FAILED',
							failure_reason='저장 실패', finished_at=now() where report_analysis_id=? and step_code='REPORT_GENERATION'
						""",
				id);

		var request =
				HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/analyses/" + id + "/retry"))
						.header("Authorization", "Bearer " + token)
						.header("Idempotency-Key", UUID.randomUUID().toString())
						.POST(HttpRequest.BodyPublishers.noBody())
						.build();
		var a = http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
		var b = http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
		for (var pending : List.of(a, b)) {
			var response = pending.get(10, TimeUnit.SECONDS);
			assertEquals(202, response.statusCode(), response.body());
			assertEquals(id, json.readTree(response.body()).required("analysisId").asLong());
		}
		var reportPath = "/api/v1/analyses/" + id + "/result-report";
		assertReportWaiting(reportPath, "PROCESSING");
		var processing = result();
		assertEquals("PROCESSING", processing.required("status").asString());
		assertTrue(processing.required("failureCode").isNull());
		assertEquals(1,
				jdbc.queryForObject(
						"""
								select count(*) from report_analysis_step where report_analysis_id=? and step_code='REPORT_GENERATION'
								and status='PROCESSING' and finished_at is null and failure_reason is null and failure_code is null and retry_count=0
								""",
						Integer.class, id));
		assertEquals(1,
				jdbc.queryForObject("select count(*) from report_analysis where content_id=?", Integer.class, content));
		assertEquals(0,
				jdbc.queryForObject("select count(*) from analysis_dispatch where analysis_id=?", Integer.class, id));
		generation.generateNext();
		var response = get(reportPath, token);
		assertEquals(200, response.statusCode(), response.body());
		var envelope = json.readTree(response.body());
		assertEquals("SUCCEEDED", envelope.required("status").asString());
		var body = envelope.required("report");
		assertEquals(before.required("areaResults"), body.required("areaResults"));
		assertEquals(before.required("totalScore"), body.required("totalScore"));
		assertEquals(firstCard, body.at("/issueGroups/0"));
		assertEquals(aiFinishedAt, Instant.parse(body.required("analyzedAt").asString()));
		assertEquals("rules", body.required("rulesetVersion").asString());
		assertEquals("prompt", body.required("promptVersion").asString());
		assertEquals(202, http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
		assertEquals(envelope, json.readTree(get(reportPath, token).body()));
	}

	private void assertReportWaiting(String path, String status) throws Exception {
		var response = get(path, token);
		assertEquals(200, response.statusCode(), response.body());
		var body = json.readTree(response.body());
		assertEquals(id, body.required("analysisId").asLong());
		assertEquals(status, body.required("status").asString());
		assertTrue(body.required("report").isNull());
		assertTrue(body.required("failure").isNull());
	}

	@Test
	void completedReportIncludesCoverageAndEmptyIssueList() throws Exception {
		var snapshot = snapshotWithCards(json.createArrayNode(), AnalysisFinishedSnapshot.Status.SUCCEEDED);
		var checks = snapshot.result();
		finished.receive(id, UUID.randomUUID(),
				new AnalysisFinishedSnapshot(id, snapshot.status(), snapshot.finishedAt(),
						null, null, snapshot.steps(),
						new AnalysisFinishedSnapshot.Result(checks.totalScore(), checks.areaResults(),
								checks.issueGroups(), new ValidationCoverage(3, 2, 1))));
		generation.generateNext();
		var aggregate = result();
		var response = get(aggregate.at("/reportGeneration/href").asString(), token);
		assertEquals(200, response.statusCode(), response.body());
		var body = json.readTree(response.body()).required("report");
		assertEquals(aggregate.required("validationCoverage"), body.required("validationCoverage"));
		assertEquals(66.67, body.at("/validationCoverage/coverageRate").asDouble());
		assertEquals(json.createArrayNode(), body.required("issueGroups"));
	}

	@Test
	void reportsStoredGenerationFailureWhileKeepingAnalysisResultsAvailable() throws Exception {
		storeResult("REPORT_GENERATION_FAILED", "[]");
		jdbc.update(
				"""
						update report_analysis_step set status='FAILED',failure_code='REPORT_GENERATION_FAILED',failure_reason='저장 실패'
						where report_analysis_id=? and step_code='REPORT_GENERATION'
						""",
				id);
		var response = get("/api/v1/analyses/" + id + "/result-report", token);
		assertEquals(200, response.statusCode(), response.body());
		var body = json.readTree(response.body());
		assertEquals("FAILED", body.required("status").asString());
		assertTrue(body.required("report").isNull());
		assertEquals("REPORT_GENERATION_FAILED", body.at("/failure/code").asString());
		assertEquals("저장 실패", body.at("/failure/reason").asString());
		assertEquals("REPORT_GENERATION_FAILED", result().required("status").asString());
	}

	@ParameterizedTest
	@CsvSource({"PARTIAL_FAILED,SKIPPED", "FAILED,SKIPPED", "CANCELLED,CANCELLED"})
	void reportCannotBeOpenedWhenGenerationWasSkippedOrCancelled(String analysis, String step) throws Exception {
		storeResult(analysis, "[]");
		jdbc.update(
				"update report_analysis_step set status=? where step_code='REPORT_GENERATION' and report_analysis_id=?",
				step, id);
		var response = get("/api/v1/analyses/" + id + "/result-report", token);
		assertEquals(409, response.statusCode(), response.body());
		assertEquals("ANALYSIS-0026", json.readTree(response.body()).required("code").asString());
	}

	@Test
	void checksReportAccessBeforeRevealingGenerationStatus() throws Exception {
		String path = "/api/v1/analyses/" + id + "/result-report";
		assertEquals(401, get(path, null).statusCode());
		assertEquals(400, get("/api/v1/analyses/0/result-report", token).statusCode());
		assertEquals(404, get("/api/v1/analyses/" + Long.MAX_VALUE + "/result-report", token).statusCode());
		var other = createMember();
		try {
			assertEquals(404, get(path, tokenFor(other)).statusCode());
		} finally {
			deleteMember(other.getId());
		}
		finished.receive(id, UUID.randomUUID(),
				snapshotWithCards(json.createArrayNode(), AnalysisFinishedSnapshot.Status.SUCCEEDED));
		generation.generateNext();
		assertEquals(200, get(path, token).statusCode());
		jdbc.update("update report_analysis set deleted_at=now() where id=?", id);
		assertEquals(404, get(path, token).statusCode());
		jdbc.update("update report_analysis set deleted_at=null where id=?", id);
		jdbc.update("update report set deleted_at=now() where id=?", report);
		assertEquals(404, get(path, token).statusCode());
	}

	@ParameterizedTest
	@ValueSource(
		strings = {"/analyses/{analysisId}/result", "/analyses/{analysisId}/result-report",
			"/analyses/{analysisId}/issue-groups", "/issue-groups/{groupId}"})
	void servedOperationMatchesPublishedContract(String path) throws Exception {
		var pointer = path.replace("/", "~1") + "/get";
		var contract = json.readTree(Files.readString(Path.of("packages/contracts/analysis/1.0.0/openapi.json")))
				.at("/paths/" + pointer);
		var docs = get("/v3/api-docs", null);
		var served = json.readTree(docs.body()).at("/paths/~1api~1v1" + pointer);
		assertEquals(contract.required("operationId"), served.required("operationId"));
		assertEquals(contract.required("responses").propertyNames(), served.required("responses").propertyNames());
		assertEquals(contract.at("/responses/200/content/application~1json/schema/$ref"),
				served.at("/responses/200/content/application~1json/schema/$ref"));
	}

	private void storeResult(String status, String groups) {
		jdbc.update("update report_analysis set status=?,ai_finished_at=now(),ai_issue_groups=?::jsonb where id=?",
				status, groups, id);
	}

	private Member createMember() {
		return members.saveAndFlush(Member.createLocal(UUID.randomUUID() + "@example.invalid", "tester", "hash"));
	}

	private String tokenFor(Member member) {
		return sessions.issue(new ValidatedMember(member.getId(), member.getPasswordHash())).accessToken();
	}

	private void deleteMember(long memberId) {
		jdbc.update("delete from refresh_token where member_id=?", memberId);
		jdbc.update("delete from member where id=?", memberId);
	}

	private static String resultPath(long analysisId) {
		return "/api/v1/analyses/" + analysisId + "/result";
	}

	private JsonNode result() throws Exception {
		var response = get(resultPath(id), token);
		assertEquals(200, response.statusCode(), response.body());
		return json.readTree(response.body());
	}

	private HttpResponse<String> get(String path, String bearer) throws Exception {
		var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
		if (bearer != null) {
			request.header("Authorization", "Bearer " + bearer);
		}
		return http.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
	}
}
