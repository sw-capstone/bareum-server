package com.bareum.server.domain.analysis.entity;

import java.time.Instant;
import java.util.UUID;

import com.bareum.server.domain.analysis.enums.AnalysisDispatchAction;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "analysis_dispatch")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class AnalysisDispatch {
	@Id
	@Column(name = "analysis_id")
	private Long analysisId;

	@Enumerated(EnumType.STRING)
	@Column(name = "next_action", nullable = false, length = 20)
	private AnalysisDispatchAction nextAction;

	@Column(name = "next_attempt_at", nullable = false)
	private Instant nextAttemptAt;

	@Column(name = "lease_token")
	private UUID leaseToken;

	@Column(name = "last_error", length = 64)
	private String lastError;
}
