package com.bareum.server.domain.member.repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.bareum.server.domain.member.entity.Member;
import com.bareum.server.domain.member.enums.MemberStatus;
import com.bareum.server.domain.member.enums.SignupMethod;

import jakarta.persistence.LockModeType;

public interface MemberRepository extends JpaRepository<Member, Long> {

	// Read only the address before taking the shared email lock; do not preload the member entity.
	@Query("select m.email from Member m where m.id = :id")
	Optional<String> findEmailById(@Param("id") long id);

	@Query("""
			select m.id as id, m.passwordHash as passwordHash, m.status as status,
			    m.signupMethod as signupMethod, m.withdrawnAt as withdrawnAt
			from Member m where upper(m.email) = upper(:email)
			    and (m.withdrawnAt is null
			        or m.status <> com.bareum.server.domain.member.enums.MemberStatus.DELETED)
			""")
	Optional<LoginAccount> findLoginAccountByEmailIgnoreCase(@Param("email") String email);

	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select m from Member m where m.id = :id")
	Optional<Member> findByIdForUpdate(@Param("id") long id);

	// The login precheck must not cache a Member before the locked issuance query.
	interface LoginAccount {
		Long getId();
		String getPasswordHash();
		MemberStatus getStatus();
		SignupMethod getSignupMethod();
		Instant getWithdrawnAt();
	}

	// Include withdrawn records so callers can inspect the complete email history.
	List<Member> findAllByEmailIgnoreCase(String email);

	// Completed withdrawals no longer reserve the address; all other states do.
	default boolean existsByEmailIgnoreCase(String email) {
		return findAllByEmailIgnoreCase(email).stream()
				.anyMatch(member -> !member.isWithdrawalCompleted());
	}

	// Historical withdrawn records must never become the reset/login target.
	default Optional<Member> findByEmailIgnoreCase(String email) {
		return findAllByEmailIgnoreCase(email).stream()
				.filter(member -> !member.isWithdrawalCompleted())
				.findFirst();
	}
}
