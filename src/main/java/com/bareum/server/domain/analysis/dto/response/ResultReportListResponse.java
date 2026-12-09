package com.bareum.server.domain.analysis.dto.response;

import java.time.Instant;
import java.util.List;

import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;

@Schema(requiredProperties = {
	"items", "currentPage", "totalPages"
})
public record ResultReportListResponse(
	@ArraySchema(maxItems = 8) List<ResultReportItem> items,
	@Schema(minimum = "1", description = "요청한 페이지 번호") int currentPage,
	@Schema(minimum = "0", description = "검색 조건에 맞는 전체 페이지 수") long totalPages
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
