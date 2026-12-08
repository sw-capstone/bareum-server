package com.bareum.server.domain.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import com.bareum.server.domain.analysis.dto.response.ResultReportListResponse.ResultReportItem;
import com.bareum.server.domain.auth.service.EmailLoginCredentialService.ValidatedMember;
import com.bareum.server.domain.auth.service.LoginSessionService;
import com.bareum.server.domain.member.entity.Member;
import com.bareum.server.domain.member.repository.MemberRepository;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class ResultReportListIntegrationTests {
	private static final String PATH = "/api/v1/result-reports";
	private static final Instant GENERATED_AT = Instant.parse("2026-12-01T12:00:00Z");

	@Autowired
	private MockMvc mvc;
	@Autowired
	private JdbcTemplate jdbc;
	@Autowired
	private JsonMapper json;
	@Autowired
	private MemberRepository members;
	@Autowired
	private LoginSessionService sessions;
	private Member owner;
	private String token;

	@BeforeEach
	void setUp() {
		owner = member();
		token = sessions.issue(new ValidatedMember(owner.getId(), owner.getPasswordHash())).accessToken();
	}

	@Test
	void returnsOnlyOwnedVisibleCardsInStableGenerationOrder() throws Exception {
		var first = report(owner, "계획서.pdf", GENERATED_AT);
		var second = report(owner, "계획서 (1).pdf", GENERATED_AT);
		var older = report(owner, "이전.pdf", GENERATED_AT.minusSeconds(1));
		file(second.reportId(), "CONVERTED_PDF", "viewer.pdf");
		report(member(), "계획서.pdf", GENERATED_AT);
		var deleted = report(owner, "삭제된 보고서.pdf", GENERATED_AT);
		jdbc.update("update report set deleted_at=now() where id=?", deleted.reportId());
		var hidden = report(owner, "삭제된 분석.pdf", GENERATED_AT);
		jdbc.update("update report_analysis set deleted_at=now() where id=?", hidden.analysisId());
		for (String state : List.of("PENDING", "PROCESSING", "PARTIAL_FAILED", "FAILED", "REPORT_GENERATION_FAILED",
				"CANCELLED")) {
			var unfinished = report(owner, state + ".pdf", GENERATED_AT);
			jdbc.update("update report_analysis set status=? where id=?", state, unfinished.analysisId());
		}

		var items = list(null);
		assertThat(items.size()).isEqualTo(3);
		assertThat(items.get(0).propertyNames()).containsExactlyInAnyOrder("resultReportId", "reportId", "analysisId",
				"filename", "generatedAt");
		assertThat(json.convertValue(items, ResultReportItem[].class)).containsExactly(second, first, older);
	}

	@Test
	void searchesOriginalFilenameWithLiteralCaseInsensitiveSubstring() throws Exception {
		var match = report(owner, "연간_Plan 50% (1).pdf", GENERATED_AT);
		report(owner, "연간XPLAN 500.pdf", GENERATED_AT);
		file(match.reportId(), "CONVERTED_PDF", "viewer.pdf");

		for (String keyword : List.of("  pLaN 50%  ", "_", "%", "연간_", "(1).PDF")) {
			assertThat(json.convertValue(list(keyword), ResultReportItem[].class)).containsExactly(match);
		}
		assertThat(list("viewer").size()).isZero();
		assertThat(list("  ").size()).isEqualTo(2);
	}

	@Test
	void returnsEmptyItemsAndDoesNotTruncateLargeLists() throws Exception {
		assertThat(list(null).size()).isZero();
		for (int i = 0; i < 21; i++) {
			report(owner, "계획서-" + i + ".pdf", GENERATED_AT);
		}
		assertThat(list("계획서").size()).isEqualTo(21);
	}

	@Test
	void requiresAuthentication() throws Exception {
		mvc.perform(get(PATH))
				.andExpect(status().isUnauthorized())
				.andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
	}

	private JsonNode list(String keyword) throws Exception {
		var request = get(PATH).header("Authorization", "Bearer " + token);
		if (keyword != null) {
			request.param("keyword", keyword);
		}
		var response = mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse();
		var body = json.readTree(response.getContentAsByteArray());
		assertThat(body.propertyNames()).containsExactly("items");
		var items = body.required("items");
		assertThat(items.isArray()).isTrue();
		return items;
	}

	private Member member() {
		return members.saveAndFlush(Member.createLocal(UUID.randomUUID() + "@example.invalid", "tester", "hash"));
	}

	private ResultReportItem report(Member member, String filename, Instant generatedAt) {
		long upload = jdbc.queryForObject("insert into report(member_id,report_type) values (?,'PLAN') returning id",
				Long.class, member.getId());
		file(upload, "ORIGINAL", filename);
		long contentId =
				jdbc.queryForObject("insert into report_content(report_id,content) values (?,'{}') returning id",
						Long.class, upload);
		long analysis = jdbc.queryForObject("""
				insert into report_analysis(content_id,request_key,ruleset_version,prompt_version,status)
				values (?,?,'rules','prompt','SUCCEEDED') returning id
				""", Long.class, contentId, UUID.randomUUID());
		long result = jdbc.queryForObject("""
				insert into analysis_result_report(report_analysis_id,generated_at) values (?,?) returning id
				""", Long.class, analysis, Timestamp.from(generatedAt));
		return new ResultReportItem(result, upload, analysis, filename, generatedAt);
	}

	private void file(long upload, String role, String filename) {
		jdbc.update("""
				insert into report_file(report_id,file_role,file_format,filename,size_bytes,object_key)
				values (?,?,'PDF',?,100,?)
				""", upload, role, filename, UUID.randomUUID().toString());
	}
}
