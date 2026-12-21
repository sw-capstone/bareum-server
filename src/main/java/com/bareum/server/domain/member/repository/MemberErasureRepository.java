package com.bareum.server.domain.member.repository;

import java.util.List;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import com.bareum.server.domain.member.entity.MemberErasure;

public interface MemberErasureRepository extends JpaRepository<MemberErasure, Long> {
	@Query("select e from MemberErasure e where e.memberId > :afterId order by e.memberId")
	List<MemberErasure> pendingAfter(long afterId, Pageable page);
}
