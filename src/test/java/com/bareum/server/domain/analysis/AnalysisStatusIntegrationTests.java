package com.bareum.server.domain.analysis;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import com.bareum.server.domain.analysis.enums.AnalysisAreaCode;
import com.bareum.server.domain.analysis.enums.AnalysisStepCode;
import com.bareum.server.domain.analysis.enums.AnalysisStepStatus;
import com.bareum.server.domain.analysis.generation.AnalysisReportGenerationJob;
import com.bareum.server.domain.analysis.progress.AnalysisFinishedSnapshot;
import com.bareum.server.domain.analysis.progress.StepProgress;
import com.bareum.server.domain.analysis.repository.AnalysisDispatchRepository;
import com.bareum.server.domain.analysis.repository.ReportAnalysisStepRepository;
import com.bareum.server.domain.analysis.service.command.AnalysisFinishedEventService;
import com.bareum.server.domain.analysis.service.command.AnalysisProgressEventService;
import com.bareum.server.domain.analysis.service.command.AnalysisStatusRecoveryService;
import com.bareum.server.domain.analysis.service.query.AnalysisStatusService;
import com.bareum.server.domain.auth.service.EmailLoginCredentialService.ValidatedMember;
import com.bareum.server.domain.auth.service.LoginSessionService;
import com.bareum.server.domain.member.entity.Member;
import com.bareum.server.domain.member.repository.MemberRepository;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
	properties = "analysis.status.poll-timeout=3s")
class AnalysisStatusIntegrationTests {
	@LocalServerPort
	private int port;
	@Autowired
	private JdbcTemplate jdbc;
	@Autowired
	private MemberRepository members;
	@Autowired
	private LoginSessionService sessions;
	@Autowired
	private AnalysisProgressEventService progress;
	@Autowired
	private AnalysisFinishedEventService finished;
	@Autowired
	private AnalysisStatusRecoveryService recovery;
	@Autowired
	private AnalysisDispatchRepository dispatch;
	@Autowired
	private AnalysisReportGenerationJob generation;
	@Autowired
	private AnalysisStatusService statuses;
	@Autowired
	private TransactionTemplate tx;
	@Autowired
	private JsonMapper json;
	@MockitoSpyBean
	private ReportAnalysisStepRepository steps;

	private final HttpClient http = HttpClient.newHttpClient();
	private final Instant start = Instant.parse("2026-12-01T00:00:00Z");
	private long owner;
	private String token;
	private long report;
	private long content;
	private long id;

	@BeforeEach
	void prepare() throws Exception {
		var member = members.saveAndFlush(Member.createLocal(UUID.randomUUID() + "@example.invalid", "tester", "hash"));
		owner = member.getId();
		token = sessions.issue(new ValidatedMember(owner, member.getPasswordHash())).accessToken();
		report = jdbc.queryForObject("insert into report(member_id,report_type) values (?,'PLAN') returning id",
				Long.class, owner);
		var input = Files.readString(Path.of("packages/contracts/report-content/1.0.0/examples/pdf.example.json"));
		content = jdbc.queryForObject("insert into report_content(report_id,content) values (?,?::jsonb) returning id",
				Long.class, report, input);
		id = jdbc.queryForObject(
				"insert into report_analysis(content_id,request_key,ruleset_version,prompt_version,status) values (?,?,'rules','prompt','PENDING') returning id",
				Long.class, content, UUID.randomUUID());
		for (var code : AnalysisStepCode.values()) {
			jdbc.update("insert into report_analysis_step(report_analysis_id,step_code,status) values (?,?,'PENDING')",
					id, code.name());
		}
		dispatch.enqueue(id);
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
		jdbc.update("delete from refresh_token where member_id=?", owner);
		jdbc.update("delete from member where id=?", owner);
	}

	@Test
	void returnsSevenOrderedStepsAndRoundedProgressOnFirstAndRepeatVisits() throws Exception {
		var initial = body(get(""));
		assertEquals(id, initial.required("analysisId").asLong());
		assertEquals(0, initial.required("version").asLong());
		assertEquals(0, initial.required("progress").asInt());
		assertEquals("PENDING", initial.required("status").asString());
		assertFalse(initial.has("message"));
		assertEquals(Arrays.stream(AnalysisStepCode.values()).map(Enum::name).toList(),
				initial.required("steps").values().stream().map(s -> s.required("stepCode").asString()).toList());
		assertTrue(initial.required("steps")
				.values()
				.stream()
				.allMatch(s -> "PENDING".equals(s.required("status").asString())));
		for (var code : List.of(AnalysisStepCode.STRUCTURE, AnalysisStepCode.REGULATION, AnalysisStepCode.EXPRESSION,
				AnalysisStepCode.CONSISTENCY, AnalysisStepCode.SUGGESTION)) {
			progress.receive(id, UUID.randomUUID(), succeeded(code));
		}
		var latest = body(get("?afterVersion=0"));
		assertEquals(71, latest.required("progress").asInt());
		assertEquals(5, latest.required("version").asLong());
		assertEquals(latest, body(get("")));
		assertEquals(latest, body(get("?afterVersion=99")));
	}

	@Test
	void missingStepsReturnTheSameDomainErrorEvenWhenAllStepsAreMissing() throws Exception {
		jdbc.update("delete from report_analysis_step where report_analysis_id=? and step_code='STRUCTURE'", id);
		var partial = get("").get();
		assertEquals(500, partial.statusCode());
		assertEquals("ANALYSIS-0023", json.readTree(partial.body()).required("code").asString());

		jdbc.update("delete from report_analysis_step where report_analysis_id=?", id);
		var empty = get("?afterVersion=0").get();
		assertEquals(500, empty.statusCode());
		assertEquals("ANALYSIS-0023", json.readTree(empty.body()).required("code").asString());
	}

	@Test
	void rejectsUnauthorizedHiddenOrInvalidRequests() throws Exception {
		assertEquals(401, send(id, "", null).get().statusCode());
		var other = members.saveAndFlush(Member.createLocal(UUID.randomUUID() + "@example.invalid", "other", "hash"));
		try {
			var otherToken = sessions.issue(new ValidatedMember(other.getId(), other.getPasswordHash())).accessToken();
			assertEquals(404, send(id, "?afterVersion=0", otherToken).get().statusCode());
		} finally {
			jdbc.update("delete from refresh_token where member_id=?", other.getId());
			jdbc.update("delete from member where id=?", other.getId());
		}
		assertEquals(404, send(Long.MAX_VALUE, "", token).get().statusCode());
		assertEquals(400, get("?afterVersion=-1").get().statusCode());
		assertEquals(400, get("?afterVersion=abc").get().statusCode());
		jdbc.update("update report_analysis set status='CANCELLED',finished_at=now(),deleted_at=now() where id=?", id);
		assertEquals(404, get("").get().statusCode());
		jdbc.update("update report_analysis set deleted_at=null where id=?", id);
		jdbc.update("update report set deleted_at=now() where id=?", report);
		assertEquals(404, get("").get().statusCode());
	}

	@Test
	void waitsForCommitAndWakesBothTabsWithTheSameVersion() throws Exception {
		var one = get("?afterVersion=0");
		var two = get("?afterVersion=0");
		verify(steps, timeout(2000).atLeast(2)).findOwnedStatus(owner, id);
		tx.executeWithoutResult(status -> {
			progress.receive(id, UUID.randomUUID(), succeeded(AnalysisStepCode.STRUCTURE));
			assertThrows(TimeoutException.class, () -> one.get(120, TimeUnit.MILLISECONDS));
			assertFalse(two.isDone());
		});
		var result = body(one);
		assertEquals(result, body(two));
		assertEquals(1, result.required("version").asLong());
		assertEquals(14, result.required("progress").asInt());
	}

	@Test
	void rolledBackOrDuplicateChangesLeaveThePollOpenUntilAnEmpty204() throws Exception {
		var eventId = UUID.randomUUID();
		progress.receive(id, eventId, succeeded(AnalysisStepCode.STRUCTURE));
		var pending = get("?afterVersion=1");
		verify(steps, timeout(2000)).findOwnedStatus(owner, id);
		tx.executeWithoutResult(transaction -> {
			progress.receive(id, UUID.randomUUID(), succeeded(AnalysisStepCode.REGULATION));
			transaction.setRollbackOnly();
		});
		progress.receive(id, eventId, succeeded(AnalysisStepCode.STRUCTURE));
		assertThrows(TimeoutException.class, () -> pending.get(200, TimeUnit.MILLISECONDS));
		var response = pending.get(6, TimeUnit.SECONDS);
		assertEquals(204, response.statusCode());
		assertTrue(response.body().isEmpty());
	}

	@Test
	void receiptRecoveryFinishedCallbackAndReportGenerationEachWakeWaitingRequests() throws Exception {
		var first = waiting(0);
		var now = Instant.now();
		var claim = dispatch.claim(now, now.plusSeconds(35)).orElseThrow();
		dispatch.accepted(claim, now, now);
		assertEquals("PROCESSING", body(first).required("status").asString());
		var second = waiting(1);
		var next = dispatch.claim(now, now.plusSeconds(35)).orElseThrow();
		recovery.restoreProgress(next, List.of(succeeded(AnalysisStepCode.STRUCTURE)), now, now);
		assertEquals(14, body(second).required("progress").asInt());

		var third = waiting(2);
		finished.receive(id, UUID.randomUUID(), successSnapshot());
		var scoring = body(third);
		assertEquals(86, scoring.required("progress").asInt());
		assertEquals("PROCESSING", scoring.required("status").asString());
		assertEquals("PROCESSING", scoring.at("/steps/6/status").asString());
		var fourth = waiting(3);
		generation.generateNext();
		var done = body(fourth);
		assertEquals("SUCCEEDED", done.required("status").asString());
		assertEquals(100, done.required("progress").asInt());
		assertEquals(4, done.required("version").asLong());
	}

	@Test
	void closedTabReleasesItsPollWhileAnalysisContinuesAndReentryShowsTheLatestState() throws Exception {
		clearInvocations(steps);
		try (var closedTab = new Socket("127.0.0.1", port)) {
			closedTab.getOutputStream()
					.write(("GET /api/v1/analyses/" + id + "/status?afterVersion=0 HTTP/1.1\r\n"
							+ "Host: 127.0.0.1:" + port + "\r\n" + "Authorization: Bearer " + token + "\r\n"
							+ "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
			closedTab.getOutputStream().flush();
			verify(steps, timeout(2000)).findOwnedStatus(owner, id);
			assertTrue(waiterRegistered());
		}
		// 변경이 없어도 대기 시간(3초)이 지나면 닫힌 탭의 대기 요청이 정리돼야 한다.
		var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
		while (waiterRegistered() && System.nanoTime() < deadline) {
			Thread.sleep(50);
		}
		assertFalse(waiterRegistered());

		var openTab = waiting(0);
		progress.receive(id, UUID.randomUUID(), succeeded(AnalysisStepCode.STRUCTURE));
		assertEquals(1, body(openTab).required("version").asLong());
		progress.receive(id, UUID.randomUUID(), succeeded(AnalysisStepCode.REGULATION));
		assertFalse(waiterRegistered());

		var reentry = body(get(""));
		assertEquals(2, reentry.required("version").asLong());
		assertEquals(29, reentry.required("progress").asInt());
		assertEquals("SUCCEEDED", reentry.at("/steps/1/status").asString());
	}

	@Test
	void partialFailureReturnsCompletedFailedAndSkippedStepsWithTheirReasons() throws Exception {
		var pending = waiting(0);
		var end = start.plusSeconds(10);
		var observed = Arrays.stream(AnalysisStepCode.values())
				.filter(code -> code != AnalysisStepCode.REPORT_GENERATION)
				.map(code -> switch (code) {
					case STRUCTURE -> succeeded(code);
					case REGULATION ->
						new StepProgress(code, AnalysisStepStatus.FAILED, start, end, "LOOKUP_TIMEOUT", "규정 조회 시간 초과");
					default -> new StepProgress(code, AnalysisStepStatus.SKIPPED, null, end, null, null);
				})
				.toList();
		finished.receive(id, UUID.randomUUID(),
				new AnalysisFinishedSnapshot(id, AnalysisFinishedSnapshot.Status.PARTIAL_FAILED,
						end, "CHECK_FAILED", "일부 검사 실패", observed,
						new AnalysisFinishedSnapshot.Result(null, List.of(), json.createArrayNode(), null)));
		var status = body(pending);
		assertEquals("PARTIAL_FAILED", status.required("status").asString());
		assertTrue(status.required("canRetryAnalysis").asBoolean());
		assertEquals("CHECK_FAILED", status.required("failureCode").asString());
		assertEquals("LOOKUP_TIMEOUT", status.at("/steps/1/failureCode").asString());
		assertEquals("규정 조회 시간 초과", status.at("/steps/1/failureReason").asString());
		assertEquals("SKIPPED", status.at("/steps/6/status").asString());
		assertEquals(14, status.required("progress").asInt());
	}

	@Test
	void publishedContractMatchesTheServedStatusEndpoint() throws Exception {
		var contract = json.readTree(Files.readString(Path.of("packages/contracts/analysis/1.0.0/openapi.json")))
				.at("/paths/~1analyses~1{analysisId}~1status/get");
		var docs =
				http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v3/api-docs")).GET().build(),
						HttpResponse.BodyHandlers.ofString());
		assertEquals(200, docs.statusCode());
		var operation = json.readTree(docs.body()).at("/paths/~1api~1v1~1analyses~1{analysisId}~1status/get");
		assertEquals(contract.required("operationId"), operation.required("operationId"));
		assertEquals(contract.required("responses").propertyNames(), operation.required("responses").propertyNames());
		assertEquals(contract.at("/responses/200/content/application~1json/schema/$ref"),
				operation.at("/responses/200/content/application~1json/schema/$ref"));
		assertEquals(List.of("analysisId", "afterVersion"), operation.required("parameters")
				.values()
				.stream()
				.map(parameter -> parameter.required("name").asString())
				.toList());
	}

	private boolean waiterRegistered() {
		AnalysisStatusService target = AopTestUtils.getUltimateTargetObject(statuses);
		var waiters = (Map<?, ?>)ReflectionTestUtils.getField(target, "waiters");
		synchronized (waiters) {
			return waiters.containsKey(id);
		}
	}

	private CompletableFuture<HttpResponse<String>> waiting(long version) {
		clearInvocations(steps);
		var poll = get("?afterVersion=" + version);
		verify(steps, timeout(2000)).findOwnedStatus(owner, id);
		return poll;
	}

	private AnalysisFinishedSnapshot successSnapshot() {
		var observed = Arrays.stream(AnalysisStepCode.values())
				.filter(code -> code != AnalysisStepCode.REPORT_GENERATION)
				.map(this::succeeded)
				.toList();
		var areas = Arrays.stream(AnalysisAreaCode.values())
				.map(code -> new AnalysisFinishedSnapshot.AreaResult(code, BigDecimal.ZERO, null))
				.toList();
		return new AnalysisFinishedSnapshot(id, AnalysisFinishedSnapshot.Status.SUCCEEDED, start.plusSeconds(10), null,
				null, observed,
				new AnalysisFinishedSnapshot.Result(BigDecimal.valueOf(100), areas, json.createArrayNode(), null));
	}

	private StepProgress succeeded(AnalysisStepCode code) {
		return new StepProgress(code, AnalysisStepStatus.SUCCEEDED, start, start.plusSeconds(10), null, null);
	}

	private JsonNode body(CompletableFuture<HttpResponse<String>> request) throws Exception {
		var response = request.get(2, TimeUnit.SECONDS);
		assertEquals(200, response.statusCode(), response.body());
		return json.readTree(response.body());
	}

	private CompletableFuture<HttpResponse<String>> get(String query) {
		return send(id, query, token);
	}

	private CompletableFuture<HttpResponse<String>> send(long analysisId, String query, String bearer) {
		var request = HttpRequest.newBuilder(
				URI.create("http://127.0.0.1:" + port + "/api/v1/analyses/" + analysisId + "/status" + query));
		if (bearer != null) {
			request.header("Authorization", "Bearer " + bearer);
		}
		return http.sendAsync(request.GET().build(), HttpResponse.BodyHandlers.ofString());
	}
}
