package com.bareum.server.domain.issue.dto;

import java.util.List;

import com.bareum.server.domain.analysis.enums.AnalysisAreaCode;
import com.bareum.server.domain.issue.dto.IssueGroupListResponse.PdfHighlight;
import com.bareum.server.domain.issue.dto.IssueGroupListResponse.SourceLocation;
import com.bareum.server.domain.issue.entity.Issue;
import com.bareum.server.domain.issue.entity.IssueEvidence;
import com.bareum.server.domain.issue.entity.IssueSuggestion;
import com.bareum.server.domain.issue.enums.EvidenceType;
import com.bareum.server.domain.issue.enums.IssueScope;
import com.bareum.server.domain.issue.enums.IssueSeverity;
import com.bareum.server.domain.issue.enums.SuggestionGenerationType;

public record IssueGroupDetailResponse(
	long groupId,
	long analysisId,
	IssueScope scope,
	String originalText,
	SourceLocation sourceLocation,
	List<PdfHighlight> pdfHighlights,
	List<Finding> issues,
	Suggestion suggestion
) {
	public record Finding(
		long issueId,
		AnalysisAreaCode areaCode,
		IssueSeverity severity,
		String title,
		String reason,
		String reviewGuidance,
		List<Evidence> evidences
	) {
		public static Finding from(Issue issue, List<Evidence> evidences) {
			return new Finding(issue.getId(), issue.getAnalysisAreaResult().getAreaCode(), issue.getSeverity(),
					issue.getTitle(), issue.getReason(), issue.getReviewGuidance(), evidences);
		}
	}

	public record Evidence(
		EvidenceType evidenceType,
		String sourceTitle,
		String sourceLocator,
		String quotedText,
		String sourceUrl
	) {
		public static Evidence from(IssueEvidence evidence) {
			return new Evidence(evidence.getEvidenceType(), evidence.getSourceTitle(), evidence.getSourceLocator(),
					evidence.getQuotedText(), evidence.getSourceUrl());
		}
	}

	public record Suggestion(
		SuggestionGenerationType generationType,
		List<Change> changes
	) {
		public static Suggestion from(IssueSuggestion suggestion) {
			var changes = suggestion.getChanges()
					.values()
					.stream()
					.map(change -> new Change(change.required("replacement").asString()))
					.toList();
			return new Suggestion(suggestion.getGenerationType(), changes);
		}
	}

	public record Change(
		String replacement
	) {
	}
}
