package com.bareum.server.domain.member;

import static org.junit.jupiter.api.Assertions.*;

import java.util.UUID;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest
class MemberWithdrawalMigrationIntegrationTests {
	@Autowired
	private DataSource dataSource;
	@Autowired
	private JdbcTemplate jdbc;

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void supportsEmptyDatabaseAndExistingDevelopWithoutChangingAccounts(boolean upgrade) {
		String schema = "withdrawal_migration_" + UUID.randomUUID().toString().replace("-", "");
		try {
			Long member = null;
			java.util.Map<String, Object> before = null;
			if (upgrade) {
				migration(schema, "2026.12.07.01.32").migrate();
				member = addMember(schema);
				before = jdbc.queryForMap("select * from " + schema + ".member where id=?", member);
			}
			var latest = migration(schema, "2026.12.17.15.00");
			var result = latest.migrate();
			if (upgrade) {
				assertEquals(2, result.migrationsExecuted);
				assertEquals(before, jdbc.queryForMap("select * from " + schema + ".member where id=?", member));
			} else {
				member = addMember(schema);
			}
			long proof = jdbc.queryForObject("insert into " + schema + ".email_verification"
					+ " (email,purpose,code_hash,expires_at) values"
					+ " ('fixture@example.invalid','ACCOUNT_WITHDRAWAL','hash',now()+interval '5 minutes') returning id",
					Long.class);
			jdbc.update("insert into " + schema + ".email_verification_outbox"
					+ " (id,verification_id,email,purpose,code_hash,key_id,code_ttl_seconds,state,queued_at,next_attempt_at,updated_at)"
					+ " values (?,?,'fixture@example.invalid','ACCOUNT_WITHDRAWAL','hash','v1',300,'SENT',now(),now(),now())",
					UUID.randomUUID(), proof);
			jdbc.update("insert into " + schema + ".member_erasure(member_id,requested_at) values (?,now())", member);
			jdbc.update(
					"insert into " + schema
							+ ".google_withdrawal_nonce(member_id,nonce_hash,expires_at) values (?,?,now())",
					member, "a".repeat(64));
			jdbc.update("delete from " + schema + ".member where id=?", member);
			assertEquals(0,
					jdbc.queryForObject("select count(*) from " + schema + ".google_withdrawal_nonce", Integer.class));
			assertEquals(0, jdbc.queryForObject("select count(*) from " + schema + ".member_erasure", Integer.class));
			latest.validate();
			assertEquals(0, latest.migrate().migrationsExecuted);
		} finally {
			jdbc.execute("drop schema if exists " + schema + " cascade");
		}
	}

	private long addMember(String schema) {
		return jdbc.queryForObject("insert into " + schema + ".member"
				+ " (email,name,password_hash,signup_method) values"
				+ " ('fixture@example.invalid','fixture','existing-hash','LOCAL') returning id", Long.class);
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
