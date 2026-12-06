package com.bareum.server.domain.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest
class IssueCascadeMigrationIntegrationTests {
	@Autowired
	private DataSource dataSource;
	@Autowired
	private JdbcTemplate jdbc;

	@Test
	void existingIssueDataSurvivesUpgradeAndOnlyDeletedParentsLoseTheirChildren() {
		String schema = "cascade_" + UUID.randomUUID().toString().replace("-", "");
		try {
			migrate(schema, "2026.12.06.00.00");
			seedTwoAnalyses(schema);
			migrate(schema, "2026.12.07.01.32");
			assertIds(schema, List.of(1L, 2L), "issue_group", "issue", "issue_suggestion", "issue_evidence");

			jdbc.update("delete from " + schema + ".issue_group where id=1");
			assertIds(schema, List.of(2L), "issue_group", "issue", "issue_suggestion", "issue_evidence");
			assertIds(schema, List.of(1L, 2L), "report_analysis", "report_analysis_area_result");

			jdbc.update("delete from " + schema + ".issue where id=2");
			assertIds(schema, List.of(), "issue", "issue_evidence");
			assertIds(schema, List.of(2L), "issue_group", "issue_suggestion");
		} finally {
			jdbc.execute("drop schema if exists " + schema + " cascade");
		}
	}

	private void migrate(String schema, String version) {
		Flyway.configure()
				.dataSource(dataSource)
				.schemas(schema)
				.defaultSchema(schema)
				.target(version)
				.load()
				.migrate();
	}

	private void assertIds(String schema, List<Long> expected, String... tables) {
		for (String table : tables) {
			assertEquals(expected,
					jdbc.queryForList("select id from " + schema + "." + table + " order by id", Long.class), table);
		}
	}

	private void seedTwoAnalyses(String schema) {
		jdbc.execute(
				"""
						insert into %1$s.member (id,email,name,signup_method) values (1,'cascade@example.invalid','tester','LOCAL');
						insert into %1$s.report (id,member_id,report_type) values (1,1,'PLAN');
						insert into %1$s.report_content (id,report_id,content) values (1,1,'{}');
						insert into %1$s.report_analysis (id,content_id,request_key,ruleset_version,prompt_version,status)
						    select id,1,gen_random_uuid(),'rules','prompt','PARTIAL_FAILED' from generate_series(1,2) id;
						insert into %1$s.report_analysis_area_result (id,report_analysis_id,area_code)
						    select id,id,'STRUCTURE' from generate_series(1,2) id;
						insert into %1$s.issue_group (id,report_analysis_id,scope,target_id)
						    select id,id,'SENTENCE',gen_random_uuid()::text from generate_series(1,2) id;
						insert into %1$s.issue (id,analysis_area_result_id,issue_group_id,severity,title,reason)
						    select id,id,id,'HIGH','제목','판정 사유' from generate_series(1,2) id;
						insert into %1$s.issue_suggestion (id,issue_group_id,changes,generation_type)
						    select id,id,'[]','LLM' from generate_series(1,2) id;
						insert into %1$s.issue_evidence (id,issue_id,evidence_type,source_title,quoted_text)
						    select id,id,'LAW','근거','인용' from generate_series(1,2) id;
						"""
						.formatted(schema));
	}
}
