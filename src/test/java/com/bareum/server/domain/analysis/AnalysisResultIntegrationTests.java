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
import java.util.Arrays;
import java.util.List;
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

import com.bareum.server.domain.analysis.entity.ValidationCoverage;
import com.bareum.server.domain.analysis.enums.AnalysisAreaCode;
import com.bareum.server.domain.analysis.enums.AnalysisStepCode;
import com.bareum.server.domain.analysis.enums.AnalysisStepStatus;
import com.bareum.server.domain.analysis.generation.AnalysisReportGenerationJob;
import com.bareum.server.domain.analysis.progress.AnalysisFinishedSnapshot;
import com.bareum.server.domain.analysis.progress.StepProgress;
import com.bareum.server.domain.analysis.service.command.AnalysisFinishedEventService;
import com.bareum.server.domain.auth.service.EmailLoginCredentialService.ValidatedMember;
import com.bareum.server.domain.auth.service.LoginSessionService;
import com.bareum.server.domain.member.entity.Member;
import com.bareum.server.domain.member.repository.MemberRepository;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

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
		jdbc.update("delete from analysis_result_report where report_analysis_id=?", id);
		jdbc.update("delete from report_analysis_area_result where report_analysis_id=?", id);
		jdbc.update("delete from report_analysis_step where report_analysis_id=?", id);
		jdbc.update("delete from report_analysis where id=?", id);
		jdbc.update("delete from report_content where id=?", content);
		jdbc.update("delete from report where id=?", report);
		deleteMember(owner);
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
		assertEquals("/api/v1/analyses/" + id + "/report", generated.at("/reportGeneration/href").asString());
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
	void servedOperationMatchesPublishedContract() throws Exception {
		var contract = json.readTree(Files.readString(Path.of("packages/contracts/analysis/1.0.0/openapi.json")))
				.at("/paths/~1analyses~1{analysisId}~1result/get");
		var docs = get("/v3/api-docs", null);
		var served = json.readTree(docs.body()).at("/paths/~1api~1v1~1analyses~1{analysisId}~1result/get");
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
