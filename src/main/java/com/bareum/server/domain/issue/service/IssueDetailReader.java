package com.bareum.server.domain.issue.service;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.stereotype.Component;

import com.bareum.server.domain.analysis.enums.AnalysisAreaCode;
import com.bareum.server.domain.issue.dto.IssueGroupDetailResponse;
import com.bareum.server.domain.issue.dto.IssueGroupDetailResponse.Evidence;
import com.bareum.server.domain.issue.dto.IssueGroupDetailResponse.Finding;
import com.bareum.server.domain.issue.dto.IssueGroupDetailResponse.Suggestion;
import com.bareum.server.domain.issue.entity.IssueGroup;
import com.bareum.server.domain.issue.enums.IssueScope;
import com.bareum.server.domain.issue.exception.IssueErrorCode;
import com.bareum.server.domain.issue.exception.IssueException;
import com.bareum.server.domain.issue.repository.IssueGroupRepository;
import com.bareum.server.domain.report.body.BodyJson;
import com.bareum.server.domain.report.exception.ReportException;
import com.bareum.server.domain.report.repository.ReportContentRepository;

import lombok.RequiredArgsConstructor;
import tools.jackson.databind.JsonNode;

@Component
@RequiredArgsConstructor
class IssueDetailReader {
	private final IssueGroupRepository groups;
	private final ReportContentRepository contents;
	private final BodyJson bodyJson = new BodyJson();

	IssueGroupDetailResponse read(IssueGroup group, JsonNode raw, Set<AnalysisAreaCode> completed) {
		var index = group.getSourceIndex();
		if (index == null || !raw.path(index).has("issues")) {
			throw new IssueException(IssueErrorCode.ISSUE_DETAIL_UNAVAILABLE);
		}
		var source = raw.get(index);
		boolean allAreasVisible = allAreasVisible(group.getScope(), raw, source, completed);
		if (!source.has("suggestion")) {
			throw new IssueException(IssueErrorCode.ISSUE_DETAIL_UNAVAILABLE);
		}
		var issues = groups.findIssues(group.getId(), completed);
		if (issues.isEmpty()) {
			throw new IssueException(IssueErrorCode.ISSUE_DETAIL_UNAVAILABLE);
		}
		var evidence = groups.findEvidence(group.getId(), completed)
				.stream()
				.collect(Collectors.groupingBy(e -> e.getIssue().getId(),
						Collectors.mapping(Evidence::from, Collectors.toList())));
		var findings = issues.stream().map(i -> Finding.from(i, evidence.getOrDefault(i.getId(), List.of()))).toList();
		// 수정안은 문장 전체에 적용되므로 숨긴 이슈가 있으면 함께 제외한다.
		var suggestion = group.getScope() == IssueScope.SENTENCE && allAreasVisible
				? groups.findSuggestion(group.getId()).map(Suggestion::from).orElse(null) : null;
		var target = group.getScope() == IssueScope.DOCUMENT ? null : originalTarget(group);
		return new IssueGroupDetailResponse(group.getId(), group.getReportAnalysis().getId(), group.getScope(),
				target == null ? null : target.originalText(), target == null ? null : target.location(),
				target == null ? List.of() : target.highlights(), findings, suggestion);
	}

	// 부분 실패 시 미수행 영역의 이슈는 DB 행이 없을 수도 있어, 카드에 포함된 전체 영역은 AI 원본에서 읽는다.
	private boolean allAreasVisible(IssueScope scope, JsonNode raw, JsonNode source, Set<AnalysisAreaCode> completed) {
		if (completed.size() == AnalysisAreaCode.values().length) {
			return true;
		}
		var targetId = source.path("targetId").asString("");
		var fragments = scope == IssueScope.SENTENCE
				? raw.values()
						.stream()
						.filter(card -> source.path("scope").equals(card.path("scope"))
								&& targetId.equalsIgnoreCase(card.path("targetId").asString("")))
				: Stream.of(source);
		var cardAreas = fragments.flatMap(card -> card.path("issues").values().stream())
				.map(issue -> issue.path("areaCode").asString(""))
				.collect(Collectors.toSet());
		var visibleAreas = completed.stream().map(Enum::name).collect(Collectors.toSet());
		if (Collections.disjoint(visibleAreas, cardAreas)) {
			throw new IssueException(IssueErrorCode.ISSUE_GROUP_NOT_FOUND);
		}
		return visibleAreas.containsAll(cardAreas);
	}

	private DocumentTargets.Target originalTarget(IssueGroup group) {
		var json = contents.findBodyJson(group.getReportAnalysis().getContent().getId())
				.orElseThrow(() -> new IssueException(IssueErrorCode.ISSUE_SOURCE_UNAVAILABLE));
		try {
			var target = new DocumentTargets(bodyJson.read(json)).find(UUID.fromString(group.getTargetId()));
			if (target != null && target.scope() == group.getScope()) {
				return target;
			}
		} catch (ReportException | IllegalArgumentException ex) {
			throw new IssueException(IssueErrorCode.ISSUE_SOURCE_UNAVAILABLE);
		}
		throw new IssueException(IssueErrorCode.ISSUE_SOURCE_UNAVAILABLE);
	}
}
