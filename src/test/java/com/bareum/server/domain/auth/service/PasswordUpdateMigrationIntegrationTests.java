package com.bareum.server.domain.auth.service;

import static org.junit.jupiter.api.Assertions.*;

import java.util.UUID;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest
class PasswordUpdateMigrationIntegrationTests {
	@Autowired
	private DataSource dataSource;
	@Autowired
	private JdbcTemplate jdbc;

	@Test
	void upgradesCurrentDevelopWithoutChangingExistingPasswordsOrRefreshSessions() {
		String schema = "password_migration_" + UUID.randomUUID().toString().replace("-", "");
		try {
			migration(schema, "2026.11.24.16.05").migrate();
			long member = jdbc.queryForObject("INSERT INTO " + schema + ".member"
					+ " (email,name,password_hash,signup_method) VALUES ('fixture@example.invalid','fixture','stored-hash','LOCAL') RETURNING id",
					Long.class);
			long session = jdbc.queryForObject("INSERT INTO " + schema + ".refresh_token"
					+ " (member_id,jti,refresh_token_hash,expires_at) VALUES (?,?,'stored-refresh-hash',now()+interval '8 hours') RETURNING id",
					Long.class, member, UUID.randomUUID());
			var before = jdbc.queryForMap("SELECT * FROM " + schema + ".refresh_token WHERE id=?", session);
			var upgrade = migration(schema, "2026.11.30.19.00");
			assertEquals(1, upgrade.migrate().migrationsExecuted);
			assertEquals(0L, jdbc.queryForObject("SELECT password_version FROM " + schema + ".member WHERE id=?",
					Long.class, member));
			assertEquals("stored-hash", jdbc.queryForObject(
					"SELECT password_hash FROM " + schema + ".member WHERE id=?", String.class, member));
			assertEquals(before, jdbc.queryForMap("SELECT * FROM " + schema + ".refresh_token WHERE id=?", session));
			upgrade.validate();
			assertEquals(0, upgrade.migrate().migrationsExecuted);
		} finally {
			jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
		}
	}

	private Flyway migration(String schema, String target) {
		return Flyway.configure()
				.dataSource(dataSource)
				.schemas(schema)
				.defaultSchema(schema)
				.locations("classpath:db/migration")
				.target(target)
				.outOfOrder(false)
				.cleanDisabled(true)
				.load();
	}
}
