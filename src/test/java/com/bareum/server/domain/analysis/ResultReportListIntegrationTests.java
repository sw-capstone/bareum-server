package com.bareum.server.domain.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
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

		var visible = page(null, null);
		assertThat(visible.required("totalPages").asInt()).isOne();
		var items = visible.required("items");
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
	void pagesFilteredResultsInStableOrderAndKeepsRequestedPageAfterDeletion() throws Exception {
		var matches = new ArrayList<ResultReportItem>();
		for (int i = 0; i < 9; i++) {
			matches.add(report(owner, "계획서-" + i + ".pdf", GENERATED_AT));
			report(owner, "별도-" + i + ".pdf", GENERATED_AT.plusSeconds(1));
		}

		var first = page("계획서", null);
		assertThat(first.required("currentPage").asInt()).isOne();
		assertThat(first.required("totalPages").asInt()).isEqualTo(2);
		assertThat(json.convertValue(first.required("items"), ResultReportItem[].class))
				.containsExactlyElementsOf(matches.reversed().subList(0, 8));

		var last = page("계획서", 2);
		assertThat(last.required("currentPage").asInt()).isEqualTo(2);
		assertThat(last.required("totalPages").asInt()).isEqualTo(2);
		assertThat(json.convertValue(last.required("items"), ResultReportItem[].class))
				.containsExactly(matches.getFirst());

		jdbc.update("update report set deleted_at=now() where id=?", matches.getFirst().reportId());
		var remaining = page("계획서", 1);
		assertThat(remaining.required("items")).isEqualTo(first.required("items"));
		assertThat(remaining.required("totalPages").asInt()).isOne();

		var removed = page("계획서", 2);
		assertThat(removed.required("items").size()).isZero();
		assertThat(removed.required("currentPage").asInt()).isEqualTo(2);
		assertThat(removed.required("totalPages").asInt()).isOne();
	}

	@Test
	void reportsEmptySearchAndOutOfRangePages() throws Exception {
		var emptyArchive = page(null, null);
		assertThat(emptyArchive.required("items").size()).isZero();
		assertThat(emptyArchive.required("currentPage").asInt()).isOne();
		assertThat(emptyArchive.required("totalPages").asInt()).isZero();

		report(owner, "계획서.pdf", GENERATED_AT);
		var empty = page("없는 파일", null);
		assertThat(empty.required("items").size()).isZero();
		assertThat(empty.required("currentPage").asInt()).isOne();
		assertThat(empty.required("totalPages").asInt()).isZero();

		var beyond = page(null, Integer.MAX_VALUE);
		assertThat(beyond.required("items").size()).isZero();
		assertThat(beyond.required("currentPage").asInt()).isEqualTo(Integer.MAX_VALUE);
		assertThat(beyond.required("totalPages").asInt()).isOne();
	}

	@Test
	void rejectsInvalidPageNumbers() throws Exception {
		for (String invalid : List.of("0", "-1", "1.5", "abc")) {
			mvc.perform(get(PATH).header("Authorization", "Bearer " + token).param("page", invalid))
					.andExpect(status().isBadRequest())
					.andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
		}
	}

	@Test
	void requiresAuthentication() throws Exception {
		mvc.perform(get(PATH))
				.andExpect(status().isUnauthorized())
				.andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
	}

	private JsonNode list(String keyword) throws Exception {
		return page(keyword, null).required("items");
	}

	private JsonNode page(String keyword, Integer page) throws Exception {
		var request = get(PATH).header("Authorization", "Bearer " + token);
		if (keyword != null) {
			request.param("keyword", keyword);
		}
		if (page != null) {
			request.param("page", page.toString());
		}
		var response = mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse();
		var body = json.readTree(response.getContentAsByteArray());
		assertThat(body.propertyNames()).containsExactlyInAnyOrder("items", "currentPage", "totalPages");
		var items = body.required("items");
		assertThat(items.isArray()).isTrue();
		return body;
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
