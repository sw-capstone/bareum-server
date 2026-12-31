package com.bareum.server.domain.auth.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.bareum.server.domain.member.entity.Member;
import com.bareum.server.domain.member.enums.MemberStatus;
import com.bareum.server.domain.member.repository.MemberRepository;
import com.bareum.server.global.security.LoginPrincipal;

import lombok.RequiredArgsConstructor;

@Repository
@RequiredArgsConstructor
public class LoginSessionRepository {
	private final MemberRepository members;
	private final LoginSessionQueryRepository sessions;
	private final JdbcTemplate jdbc;

	public Optional<Member> findMemberForUpdate(long memberId) {
		return members.findByIdForUpdate(memberId);
	}

	public void replaceRefresh(
		long memberId,
		UUID family,
		String refreshHash,
		Instant sessionExpiry,
		boolean keepSignedIn,
		Instant now
	) {
		jdbc.update(
				"""
						INSERT INTO refresh_token(member_id,jti,expires_at,created_at,updated_at,
						    refresh_token_hash,keep_signed_in,revoked_at)
						VALUES(?,?,?,?,?,?,?,NULL)
						ON CONFLICT(member_id) DO UPDATE SET jti=EXCLUDED.jti,expires_at=EXCLUDED.expires_at,
						    created_at=EXCLUDED.created_at,updated_at=EXCLUDED.updated_at,
						    refresh_token_hash=EXCLUDED.refresh_token_hash,keep_signed_in=EXCLUDED.keep_signed_in,revoked_at=NULL
						""",
				memberId, family, Timestamp.from(sessionExpiry), Timestamp.from(now), Timestamp.from(now),
				refreshHash, keepSignedIn);
	}

	public Optional<LoginPrincipal> findActivePrincipal(long memberId, UUID family, long passwordVersion, Instant now) {
		return sessions.findActivePrincipal(memberId, family, passwordVersion, now, MemberStatus.ACTIVE);
	}

	public void revokeFamily(long memberId, UUID family, Instant now, Instant expiresAt) {
		if (!expiresAt.isAfter(now))
			return;
		jdbc.update("""
				INSERT INTO revoked_login_session(family_id,member_id,revoked_at,expires_at) VALUES(?,?,?,?)
				ON CONFLICT(family_id) DO UPDATE SET
				    expires_at=GREATEST(revoked_login_session.expires_at,EXCLUDED.expires_at)
				WHERE revoked_login_session.member_id=EXCLUDED.member_id
				""", family, memberId, Timestamp.from(now), Timestamp.from(expiresAt));
	}

	public void deleteExpiredRevocations(Instant now) {
		sessions.deleteExpired(now);
	}

	public Optional<Session> findRefreshForUpdate(long memberId) {
		return jdbc.query(
				"SELECT id,jti,refresh_token_hash,expires_at,keep_signed_in,revoked_at FROM refresh_token WHERE member_id=? FOR UPDATE",
				(rs, n) -> new Session(rs.getLong("id"), rs.getObject("jti", UUID.class),
						rs.getString("refresh_token_hash"),
						rs.getTimestamp("expires_at").toInstant(), rs.getBoolean("keep_signed_in"),
						rs.getTimestamp("revoked_at") != null),
				memberId).stream().findFirst();
	}

	public void revokeRefresh(Session session, Instant now) {
		jdbc.update("UPDATE refresh_token SET revoked_at=?,updated_at=? WHERE id=? AND jti=? AND revoked_at IS NULL",
				Timestamp.from(now), Timestamp.from(now), session.id(), session.family());
	}

	/** 로그아웃은 만료된 세션도 종료하므로 소비 이력의 만료 시각을 제한하지 않는다. */
	public boolean wasConsumed(String hash, Session session) {
		return Boolean.TRUE.equals(jdbc.queryForObject("""
				select exists (select 1 from used_refresh_token
				where token_hash=? and session_id=? and family_id=?)
				""", Boolean.class, hash, session.id(), session.family()));
	}

	public record Session(
		long id,
		UUID family,
		String refreshHash,
		Instant expiresAt,
		boolean keepSignedIn,
		boolean revoked
	) {
		@Override
		public String toString() { return "Session[redacted]"; }
	}
}
