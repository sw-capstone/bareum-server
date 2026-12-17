package com.bareum.server.domain.member.entity;

import java.time.Instant;
import java.util.Objects;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/** 파기가 끝날 때까지 이전 회원 ID만 추적한다. 완료 시 회원 행과 함께 삭제한다. */
@Entity
@Table(name = "member_erasure")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class MemberErasure {
	@Id
	@Column(name = "member_id")
	private Long memberId;

	@Column(name = "requested_at", nullable = false)
	private Instant requestedAt;

	private MemberErasure(long memberId, Instant requestedAt) {
		this.memberId = memberId;
		this.requestedAt = Objects.requireNonNull(requestedAt);
	}

	public static MemberErasure request(long memberId, Instant now) {
		return new MemberErasure(memberId, now);
	}
}
