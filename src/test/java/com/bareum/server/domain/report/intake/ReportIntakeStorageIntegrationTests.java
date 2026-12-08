package com.bareum.server.domain.report.intake;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import com.bareum.server.domain.member.entity.Member;
import com.bareum.server.domain.report.dto.response.ReportUploadResponse;
import com.bareum.server.domain.report.entity.Report;
import com.bareum.server.domain.report.entity.ReportFile;
import com.bareum.server.domain.report.entity.ReportIntakeRequest;
import com.bareum.server.domain.report.entity.ReportParseAttempt;
import com.bareum.server.domain.report.enums.ExtractionQuality;
import com.bareum.server.domain.report.job.ReportIntakeRetentionJob;
import com.bareum.server.domain.report.repository.ReportIntakeRequestRepository;
import com.bareum.server.domain.report.service.command.ReportIntakeCommandService;

import jakarta.persistence.EntityManager;
import tools.jackson.databind.json.JsonMapper;

/** 실제 DB에서 접수 기록의 저장 제약과 만료 기록 정리를 검증한다. */
@SpringBootTest
@Transactional
class ReportIntakeStorageIntegrationTests {
	@Autowired
	private EntityManager entities;
	@Autowired
	private JdbcTemplate jdbc;
	@Autowired
	private ReportIntakeRequestRepository requests;
	@Autowired
	private ReportIntakeCommandService commands;
	private final JsonMapper mapper = JsonMapper.builder().build();

	@Test
	void filenameReservationsAreScopedToTheMemberAndFitUnicodeFilenamesAtTheLimit() {
		var first = persistMember();
		var other = persistMember();
		String stem = "📄".repeat(251);
		String filename = stem + ".PDF";
		assertEquals(filename, reserveFilename(first, filename));
		assertEquals(filename, reserveFilename(other, filename));
		String suffixed = "📄".repeat(247) + " (1).PDF";
		assertEquals(suffixed, reserveFilename(first, suffixed));
		assertEquals("📄".repeat(247) + " (2).PDF", reserveFilename(first, filename));
	}

	private String reserveFilename(Member owner, String filename) {
		return commands.reserve(owner.getId(), UUID.randomUUID(), IntakeFixtures.HASH,
				"reports/" + UUID.randomUUID() + ".pdf", filename).filename();
	}

	@Test
	void requestKeysAreUniquePerMemberButCanBeUsedByDifferentMembers() {
		Member first = persistMember();
		Member second = persistMember();
		UUID key = UUID.randomUUID();
		entities.persist(ReportIntakeRequest.reserve(first, key, IntakeFixtures.HASH, IntakeFixtures.NOW));
		entities.persist(ReportIntakeRequest.reserve(second, key, IntakeFixtures.HASH, IntakeFixtures.NOW));
		entities.flush();
		assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM report_intake_request WHERE request_key = ?",
				Integer.class, key));
		assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
				INSERT INTO report_intake_request(member_id,request_key,request_fingerprint,status,requested_at,
				                                 processing_deadline_at)
				VALUES(?,?,?,'PROCESSING',now(),now() + INTERVAL '1 minute')
				""", first.getId(), key, IntakeFixtures.HASH));
	}

	@Test
	void expandedErrorColumnAndSourceIdentitySurviveReload() {
		Report report = persistReport(persistMember());
		var original = persistOriginal(report);
		var attempt = ReportParseAttempt.request(report);
		attempt.start(IntakeFixtures.NOW);
		attempt.fail("SOURCE_DOWNLOAD_TEMPORARY_FAILURE", IntakeFixtures.NOW.plusSeconds(1));
		entities.persist(attempt);
		entities.flush();
		Long id = attempt.getId();
		entities.clear();
		var reloaded = entities.find(ReportParseAttempt.class, id);
		assertEquals("SOURCE_DOWNLOAD_TEMPORARY_FAILURE", reloaded.getErrorCode());
		var source = entities.find(ReportFile.class, original.getId());
		assertEquals(reloaded.getReport().getId(), source.getReport().getId());
		assertEquals(IntakeFixtures.HASH, source.getSha256());
		assertEquals("version-1", source.getVersionId());
	}

	@Test
	void completedResponseAndExpiryAreStoredAsJsonObject() {
		var member = persistMember();
		var request = IntakeFixtures.request(member);
		request.complete(504, mapper.createObjectNode().put("code", "REPORT-0031"), IntakeFixtures.NOW.plusSeconds(1));
		entities.persist(request);
		entities.flush();
		Long id = request.getId();
		entities.clear();
		var loaded = requests.findForUpdate(member.getId(), request.getRequestKey()).orElseThrow();
		assertEquals(id, loaded.getId());
		assertEquals(504, loaded.getResponseStatus());
		assertEquals("REPORT-0031", loaded.getResponseBody().get("code").asString());
		assertEquals("object", jdbc.queryForObject(
				"SELECT jsonb_typeof(response_body) FROM report_intake_request WHERE id = ?", String.class, id));
	}

	@Test
	void successfulPartialIntakeReloadsTheSameContentAndAttemptIds() throws Exception {
		Member member = persistMember();
		Report report = persistReport(member);
		var content = IntakeFixtures.content(report);
		entities.persist(content);
		var attempt = ReportParseAttempt.request(report);
		attempt.start(IntakeFixtures.NOW);
		attempt.complete(content, ExtractionQuality.PARTIAL, mapper.createArrayNode(),
				IntakeFixtures.NOW.plusSeconds(1));
		entities.persist(attempt);
		var request = attachOriginal(persistOriginal(report));
		request.attachAttempt(attempt);
		request.complete(201, mapper.valueToTree(ReportUploadResponse.from(attempt, "보고서.pdf")),
				IntakeFixtures.NOW.plusSeconds(2));
		entities.persist(request);
		entities.flush();
		Long requestId = request.getId();
		Long attemptId = attempt.getId();
		Long contentId = content.getId();
		entities.clear();
		var loaded = entities.find(ReportIntakeRequest.class, requestId);
		assertEquals(attemptId, loaded.getParseAttempt().getId());
		assertEquals(contentId, loaded.getParseAttempt().getProducedContent().getId());
		assertEquals("PARTIAL", loaded.getResponseBody().get("extractionQuality").asString());
		assertEquals(contentId.longValue(), loaded.getResponseBody().get("contentId").asLong());
	}

	@Test
	void reportCanBeStoredBeforeItsFirstAttempt() {
		var report = persistReport(persistMember());
		var request = attachOriginal(persistOriginal(report));
		entities.persist(request);
		entities.flush();
		entities.clear();

		var loaded = entities.find(ReportIntakeRequest.class, request.getId());
		assertEquals(report.getId(), loaded.getReport().getId());
		assertNull(loaded.getParseAttempt());
	}

	@Test
	void databaseRejectsAnAttemptPairedWithAnotherReport() {
		Member member = persistMember();
		Report report = persistReport(member);
		Report otherReport = persistReport(member);
		var attempt = ReportParseAttempt.request(report);
		entities.persist(attempt);
		var request = attachOriginal(persistOriginal(report));
		request.attachAttempt(attempt);
		entities.persist(request);
		entities.flush();
		assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
				"UPDATE report_intake_request SET report_id = ? WHERE id = ?", otherReport.getId(), request.getId()));
	}

	@Test
	void retentionJobUsesCompletionTimeAndPreservesProcessingAndUncollectedOrphans() {
		Member member = persistMember();
		var expired = terminalRequest(member);
		var processing = IntakeFixtures.request(member);
		var orphan = terminalRequest(member);
		// Even a crash before cleanup scheduling must not lose the planned S3 key.
		var planned = IntakeFixtures.request(member);
		planned.reserveSource("reports/uncertain-upload.pdf", "보고서.pdf");
		planned.complete(500, mapper.createObjectNode(), IntakeFixtures.NOW.plusSeconds(1));
		var collecting = IntakeFixtures.request(member);
		collecting.reserveSource("reports/orphan.pdf", "보고서.pdf");
		collecting.complete(500, mapper.createObjectNode(), IntakeFixtures.NOW.plusSeconds(1));
		collecting.scheduleOrphanCleanup(IntakeFixtures.NOW.plusSeconds(2));
		for (var request : new ReportIntakeRequest[] {expired, processing, orphan, planned, collecting}) {
			entities.persist(request);
		}
		entities.flush();
		var beforeExpiry = new ReportIntakeRetentionJob(commands,
				Clock.fixed(IntakeFixtures.NOW.plusSeconds(86_400), ZoneOffset.UTC));
		assertEquals(0, beforeExpiry.purgeExpiredRequests());
		var atExpiry = new ReportIntakeRetentionJob(commands,
				Clock.fixed(IntakeFixtures.NOW.plusSeconds(86_401), ZoneOffset.UTC));
		assertEquals(2, atExpiry.purgeExpiredRequests());
		assertEquals(3, jdbc.queryForObject("SELECT count(*) FROM report_intake_request WHERE member_id = ?",
				Integer.class, member.getId()));
		collecting.markOrphanDeleted(IntakeFixtures.NOW.plusSeconds(3));
		entities.flush();
		assertEquals(1, atExpiry.purgeExpiredRequests());
	}

	@Test
	void retentionPreservesAttachedReportsWithPendingSourceDeletion() {
		Member member = persistMember();
		Report report = persistReport(member);
		var attempt = ReportParseAttempt.request(report);
		attempt.start(IntakeFixtures.NOW);
		attempt.fail("PARSER_FAILED", IntakeFixtures.NOW.plusSeconds(1));
		entities.persist(attempt);
		var original = persistOriginal(report);
		var request = attachOriginal(original);
		request.attachAttempt(attempt);
		request.complete(500, mapper.createObjectNode(), IntakeFixtures.NOW.plusSeconds(2));
		original.scheduleDeletion(IntakeFixtures.NOW.plusSeconds(2), IntakeFixtures.NOW.plusSeconds(2));
		entities.persist(request);
		entities.flush();
		var now = IntakeFixtures.NOW.plusSeconds(90_000);
		var job = new ReportIntakeRetentionJob(commands, Clock.fixed(now, ZoneOffset.UTC));
		assertEquals(0, job.purgeExpiredRequests());
		original.markS3Deleted(now);
		entities.flush();
		assertEquals(1, job.purgeExpiredRequests());
		assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM report WHERE id = ?", Integer.class, report.getId()));
	}

	@Test
	void databaseRejectsTwoActiveAttemptsForTheSameReport() {
		var report = persistReport(persistMember());
		entities.persist(ReportParseAttempt.request(report));
		entities.flush();
		assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
				"INSERT INTO report_parse_attempt(report_id) VALUES (?)", report.getId()));
	}

	@Test
	void failedAttemptAllowsANewAttemptWithoutReplacingHistory() {
		var report = persistReport(persistMember());
		var first = ReportParseAttempt.request(report);
		first.start(IntakeFixtures.NOW);
		first.fail("CAPACITY_EXCEEDED", IntakeFixtures.NOW.plusSeconds(1));
		entities.persist(first);
		entities.persist(ReportParseAttempt.request(report));
		entities.flush();
		assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM report_parse_attempt WHERE report_id = ?",
				Integer.class, report.getId()));
	}

	private Member persistMember() {
		Member member = IntakeFixtures.member();
		entities.persist(member);
		return member;
	}

	private Report persistReport(Member member) {
		Report report = IntakeFixtures.report(member);
		entities.persist(report);
		return report;
	}

	private ReportFile persistOriginal(Report report) {
		var original = IntakeFixtures.original(report);
		entities.persist(original);
		return original;
	}

	private ReportIntakeRequest attachOriginal(ReportFile file) {
		var request = IntakeFixtures.request(file.getReport().getMember());
		request.reserveSource(file.getObjectKey(), file.getFilename());
		request.recordUploadedSource(IntakeFixtures.source(file.getObjectKey()));
		request.attachReport(file);
		return request;
	}

	private ReportIntakeRequest terminalRequest(Member member) {
		var request = IntakeFixtures.request(member);
		request.complete(500, mapper.createObjectNode(), IntakeFixtures.NOW.plusSeconds(1));
		return request;
	}
}
