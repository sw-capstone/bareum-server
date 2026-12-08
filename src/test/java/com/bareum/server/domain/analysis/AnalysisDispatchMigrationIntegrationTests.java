package com.bareum.server.domain.analysis;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest
class AnalysisDispatchMigrationIntegrationTests {
	@Autowired
	private DataSource dataSource;
	@Autowired
	private JdbcTemplate jdbc;

	@Test
	void upgradesPendingAndRunningAnalysesWithoutResubmittingRunningOrFinishedWork() {
		String schema = "dispatch_" + UUID.randomUUID().toString().replace("-", "");
		try {
			migrate(schema, "2026.11.24.16.05");
			jdbc.update("insert into " + schema + ".member (id, email, name, signup_method) "
					+ "values (1, 'dispatch@example.invalid', 'tester', 'LOCAL')");
			jdbc.update("insert into " + schema + ".report (id, member_id, report_type, deleted_at) "
					+ "values (1, 1, 'PLAN', null), (2, 1, 'PLAN', now())");
			jdbc.update("insert into " + schema + ".report_content (id, report_id, content) "
					+ "values (1, 1, '{}'), (2, 2, '{}')");
			jdbc.update(
					"""
							insert into %s.report_analysis (id, content_id, request_key, ruleset_version, prompt_version, status)
							select id, content_id, gen_random_uuid(), 'rules', 'prompt', status
							from (values (1, 1, 'PENDING'), (2, 1, 'PROCESSING'), (3, 1, 'SUCCEEDED'),
							    (4, 1, 'CANCELLED'), (5, 1, 'FAILED'), (6, 2, 'PENDING')) a(id, content_id, status)
							"""
							.formatted(schema));

			migrate(schema, "2026.12.01.00.00");
			assertEquals(List.of("1:SUBMIT", "2:CHECK_PROGRESS"),
					jdbc.queryForList("select analysis_id || ':' || next_action from " + schema
							+ ".analysis_dispatch order by analysis_id", String.class));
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
}
