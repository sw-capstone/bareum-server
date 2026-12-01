package com.bareum.server.domain.analysis.repository;

import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

@Repository
@RequiredArgsConstructor
public class AnalysisProgressEventRepository {
	private final JdbcTemplate jdbcTemplate;

	public boolean recordIfNew(long analysisId, UUID eventId) {
		return jdbcTemplate.update("""
				insert into analysis_progress_event (analysis_id, event_id) values (?, ?)
				on conflict (analysis_id, event_id) do nothing
				""", analysisId, eventId) == 1;
	}
}
