package com.bareum.server.domain.issue.dto;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.bareum.server.domain.analysis.enums.AnalysisAreaCode;
import com.bareum.server.domain.issue.enums.IssueScope;
import com.bareum.server.domain.issue.enums.IssueSeverity;

public record IssueGroupListResponse(
	long analysisId,
	List<Card> issueGroups
) {
	public record Card(
		long groupId,
		String summary,
		IssueScope scope,
		IssueSeverity representativeSeverity,
		Set<IssueSeverity> severities,
		Set<AnalysisAreaCode> areaCodes,
		SourceLocation sourceLocation,
		List<PdfHighlight> pdfHighlights
	) {
	}

	public record SourceLocation(
		UUID targetId,
		UUID blockId,
		UUID cellId,
		Integer start,
		Integer end
	) {
	}

	public record PdfHighlight(
		int page,
		List<Double> bbox,
		String precision,
		String coordinateSystem
	) {
	}
}
