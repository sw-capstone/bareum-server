package com.bareum.server.domain.analysis.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

@Repository
@RequiredArgsConstructor
public class AnalysisDispatchRepository {
	private final JdbcTemplate jdbc;

	public void enqueue(long analysisId) {
		jdbc.update("insert into analysis_dispatch (analysis_id) values (?)", analysisId);
	}
}
