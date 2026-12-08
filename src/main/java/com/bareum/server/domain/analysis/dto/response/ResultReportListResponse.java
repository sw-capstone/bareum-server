package com.bareum.server.domain.analysis.dto.response;

import java.time.Instant;
import java.util.List;

public record ResultReportListResponse(
	List<ResultReportItem> items
) {
	public record ResultReportItem(
		long resultReportId,
		long reportId,
		long analysisId,
		String filename,
		Instant generatedAt
	) {
	}
}
