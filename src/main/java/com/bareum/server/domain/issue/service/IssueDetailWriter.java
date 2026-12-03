package com.bareum.server.domain.issue.service;

import java.util.function.Function;

import org.springframework.stereotype.Repository;

import com.bareum.server.domain.analysis.entity.ReportAnalysisAreaResult;
import com.bareum.server.domain.analysis.enums.AnalysisAreaCode;
import com.bareum.server.domain.issue.entity.Issue;
import com.bareum.server.domain.issue.entity.IssueEvidence;
import com.bareum.server.domain.issue.entity.IssueGroup;
import com.bareum.server.domain.issue.entity.IssueSuggestion;
import com.bareum.server.domain.issue.snapshot.IssueCardDetailsV1;

import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;

@Repository
@RequiredArgsConstructor
class IssueDetailWriter {
	private final EntityManager entities;

	void save(
		IssueGroup group,
		IssueCardDetailsV1 details,
		Function<AnalysisAreaCode, ReportAnalysisAreaResult> areaForIssue
	) {
		for (var finding : details.issues()) {
			var area = areaForIssue.apply(finding.areaCode());
			if (area == null) {
				continue;
			}
			var issue = Issue.create(area, group, finding.severity(), finding.title(), finding.reason(),
					finding.reviewGuidance());
			entities.persist(issue);
			for (var evidence : finding.evidences()) {
				entities.persist(IssueEvidence.create(issue, evidence.type(), evidence.title(), evidence.locator(),
						evidence.quote(), evidence.url(), null, null));
			}
		}
		var suggestion = details.suggestion();
		if (suggestion != null) {
			entities.persist(IssueSuggestion.create(group, suggestion.changes(), suggestion.type()));
		}
	}
}
