package com.bareum.server.domain.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import com.bareum.server.domain.auth.service.EmailLoginCredentialService.ValidatedMember;
import com.bareum.server.domain.auth.service.LoginSessionService;
import com.bareum.server.domain.member.entity.Member;
import com.bareum.server.domain.member.repository.MemberRepository;
import com.bareum.server.domain.report.repository.ReportContentRepository;
import com.bareum.server.domain.report.repository.ReportFileRepository;
import com.bareum.server.domain.report.service.ReportIntakeMaintenanceService;
import com.bareum.server.domain.report.source.ReportSourceStore;

@SpringBootTest
@AutoConfigureMockMvc
class ReportDeletionIntegrationTests {
	private static final String DELETE_PATH = "/api/v1/reports/{reportId}";
	@Autowired
	private MockMvc mvc;
	@Autowired
	private JdbcTemplate jdbc;
	@Autowired
	private MemberRepository members;
	@Autowired
	private LoginSessionService sessions;
	@Autowired
	private ReportContentRepository contents;
	@Autowired
	private ReportIntakeMaintenanceService maintenance;
	@MockitoBean
	private ReportSourceStore store;
	@MockitoSpyBean
	private ReportFileRepository files;
	private Member owner;
	private String bearer;

	@BeforeEach
	void setUp() {
		owner = members.saveAndFlush(Member.createLocal(UUID.randomUUID() + "@example.invalid", "tester", "hash"));
		bearer = "Bearer " + sessions.issue(new ValidatedMember(owner.getId(), owner.getPasswordHash())).accessToken();
	}

	@Test
	void deletesAllRunsOfOneUploadAndReplaysWithoutRescheduling() throws Exception {
		long report = upload("계획서.pdf");
		long other = upload("계획서 (1).pdf");
		long failed = analysis(report, "FAILED");
		analysis(report, "CANCELLED");
		long success = analysis(report, "SUCCEEDED");
		long otherSuccess = analysis(other, "SUCCEEDED");
		jdbc.update("insert into analysis_result_report(report_analysis_id,generated_at) values (?,now()),(?,now())",
				success, otherSuccess);
		long group = jdbc.queryForObject(
				"insert into issue_group(report_analysis_id,scope) values (?,'DOCUMENT') returning id", Long.class,
				success);

		remove(report, 204);
		var deleted = jdbc.queryForObject("select deleted_at from report where id=?", Timestamp.class, report);
		assertThat(deleted).isNotNull();
		assertThat(jdbc.queryForList(
				"""
						select a.deleted_at from report_analysis a join report_content c on c.id=a.content_id where c.report_id=?
						""",
				Timestamp.class, report)).containsExactly(deleted, deleted, deleted);
		assertThat(contents.findBodyJson(contentId(report))).isEmpty();
		assertThat(contents.findBodyJson(contentId(other))).isPresent();
		assertThat(jdbc.queryForObject("select count(*) from analysis_result_report where report_analysis_id=?",
				Integer.class, success)).isOne();
		mvc.perform(get("/api/v1/result-reports").header(HttpHeaders.AUTHORIZATION, bearer))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.items.length()").value(1))
				.andExpect(jsonPath("$.items[0].analysisId").value(otherSuccess));
		for (String path : List.of("/api/v1/analyses/" + success + "/result-report", "/api/v1/issue-groups/" + group,
				"/api/v1/reports/" + report + "/preview")) {
			mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, bearer)).andExpect(status().isNotFound());
		}
		mvc.perform(post("/api/v1/analyses/{id}/retry", failed).header(HttpHeaders.AUTHORIZATION, bearer)
				.header("Idempotency-Key", UUID.randomUUID())).andExpect(status().isNotFound());

		remove(report, 204);
		assertThat(
				jdbc.queryForObject("select cleanup_after from report_file where report_id=?", Timestamp.class, report))
				.isEqualTo(deleted);
		assertThat(jdbc.queryForObject(
				"select count(*) from report_file where report_id=? and deleted_at=? and s3_deleted_at is null",
				Integer.class, report, deleted)).isOne();
		assertThat(
				jdbc.queryForObject("select cleanup_after from report_file where report_id=?", Timestamp.class, other))
				.isNull();
		maintenance.deleteSources();
		remove(report, 204);
		maintenance.deleteSources();
		verify(store, times(1)).delete(anyString(), eq("version-1"));
	}

	@ParameterizedTest
	@ValueSource(strings = {"PENDING", "PROCESSING", "REPORT_GENERATION"})
	void rejectsWholeUploadWhileWorkIsInProgress(String stage) throws Exception {
		long report = upload("계획서.pdf");
		analysis(report, "FAILED");
		boolean generating = stage.equals("REPORT_GENERATION");
		long active = analysis(report, generating ? "PROCESSING" : stage);
		if (generating) {
			jdbc.update(
					"insert into report_analysis_step(report_analysis_id,step_code,status) values (?,'REPORT_GENERATION','PROCESSING')",
					active);
		}
		remove(report, 409);
		assertUntouched(report);
	}

	@Test
	void rollsBackDatabaseDeletionWhenFileSchedulingFails() throws Exception {
		long report = upload("계획서.pdf");
		analysis(report, "FAILED");
		doThrow(new DataAccessResourceFailureException("fixture")).when(files).findByReportIdOrderById(report);
		remove(report, 500);
		assertUntouched(report);
	}

	@Test
	void retriesOnlyTheFileWhoseStorageDeletionFailed() throws Exception {
		long report = upload("계획서.hwpx");
		String converted = "reports/" + UUID.randomUUID() + ".pdf";
		jdbc.update("""
				insert into report_file(report_id,file_role,file_format,filename,size_bytes,object_key,version_id)
				values (?,'CONVERTED_PDF','PDF','계획서.pdf',1,?,'version-2')
				""", report, converted);
		doThrow(new IllegalStateException("fixture")).doNothing().when(store).delete(converted, "version-2");
		remove(report, 204);
		maintenance.deleteSources();
		assertThat(jdbc.queryForList("select file_role from report_file where report_id=? and s3_deleted_at is null",
				String.class, report)).containsExactly("CONVERTED_PDF");
		maintenance.deleteSources();
		assertThat(
				jdbc.queryForObject("select count(*) from report_file where report_id=? and s3_deleted_at is not null",
						Integer.class, report))
				.isEqualTo(2);
		verify(store, times(1)).delete(anyString(), eq("version-1"));
		verify(store, times(2)).delete(converted, "version-2");
	}

	@Test
	void hidesOwnershipAndRequiresBearerAuthentication() throws Exception {
		long report = upload("계획서.pdf");
		var other = members.saveAndFlush(Member.createLocal(UUID.randomUUID() + "@example.invalid", "tester", "hash"));
		try {
			var otherToken = sessions.issue(new ValidatedMember(other.getId(), other.getPasswordHash())).accessToken();
			for (long id : List.of(report, Long.MAX_VALUE)) {
				mvc.perform(delete(DELETE_PATH, id).header(HttpHeaders.AUTHORIZATION, "Bearer " + otherToken))
						.andExpect(status().isNotFound())
						.andExpect(jsonPath("$.code").value("REPORT-0038"));
			}
			mvc.perform(delete(DELETE_PATH, report)).andExpect(status().isUnauthorized());
			remove(0, 400);
			assertUntouched(report);
		} finally {
			removeMember(other);
		}
	}

	private void remove(long report, int expected) throws Exception {
		var result = mvc.perform(delete(DELETE_PATH, report).header(HttpHeaders.AUTHORIZATION, bearer))
				.andExpect(status().is(expected));
		if (expected == 204) {
			result.andExpect(content().string(""));
		}
	}

	private long upload(String filename) {
		long id = jdbc.queryForObject("insert into report(member_id,report_type) values (?,'PLAN') returning id",
				Long.class, owner.getId());
		jdbc.update("insert into report_content(report_id,content) values (?,'{}')", id);
		jdbc.update("""
				insert into report_file(report_id,file_role,file_format,filename,size_bytes,object_key,version_id)
				values (?,'ORIGINAL',?,?,1,?,'version-1')
				""", id, filename.endsWith(".hwpx") ? "HWPX" : "PDF", filename, "reports/" + UUID.randomUUID());
		return id;
	}

	private long contentId(long report) {
		return jdbc.queryForObject("select id from report_content where report_id=?", Long.class, report);
	}

	private long analysis(long report, String status) {
		return jdbc.queryForObject("""
				insert into report_analysis(content_id,request_key,ruleset_version,prompt_version,status)
				values (?,?,'rules','prompt',?) returning id
				""", Long.class, contentId(report), UUID.randomUUID(), status);
	}

	private void assertUntouched(long report) {
		assertThat(jdbc.queryForObject("select deleted_at from report where id=?", Timestamp.class, report)).isNull();
		assertThat(contents.findBodyJson(contentId(report))).isPresent();
		assertThat(jdbc.queryForObject(
				"select count(*) from report_analysis where content_id=? and deleted_at is not null", Integer.class,
				contentId(report))).isZero();
		assertThat(jdbc.queryForObject(
				"select count(*) from report_file where report_id=? and (cleanup_after is not null or deleted_at is not null)",
				Integer.class, report)).isZero();
		verifyNoInteractions(store);
	}

	@AfterEach
	void cleanUp() {
		String reports = "select id from report where member_id=?";
		String bodies = "select id from report_content where report_id in (" + reports + ")";
		String analyses = "select id from report_analysis where content_id in (" + bodies + ")";
		for (String table : List.of("analysis_result_report", "report_analysis_step", "issue_group")) {
			jdbc.update("delete from " + table + " where report_analysis_id in (" + analyses + ")", owner.getId());
		}
		jdbc.update("delete from report_analysis where content_id in (" + bodies + ")", owner.getId());
		jdbc.update("delete from report_content where report_id in (" + reports + ")", owner.getId());
		jdbc.update("delete from report_file where report_id in (" + reports + ")", owner.getId());
		jdbc.update("delete from report where member_id=?", owner.getId());
		removeMember(owner);
	}

	private void removeMember(Member member) {
		jdbc.update("delete from refresh_token where member_id=?", member.getId());
		jdbc.update("delete from member where id=?", member.getId());
	}
}
