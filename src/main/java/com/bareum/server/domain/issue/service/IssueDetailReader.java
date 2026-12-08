package com.bareum.server.domain.issue.service;

import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.bareum.server.domain.analysis.entity.ReportAnalysis;
import com.bareum.server.domain.analysis.enums.AnalysisAreaCode;
import com.bareum.server.domain.issue.dto.IssueGroupDetailResponse;
import com.bareum.server.domain.issue.dto.IssueGroupDetailResponse.Evidence;
import com.bareum.server.domain.issue.dto.IssueGroupDetailResponse.Finding;
import com.bareum.server.domain.issue.dto.IssueGroupDetailResponse.Suggestion;
import com.bareum.server.domain.issue.entity.IssueGroup;
import com.bareum.server.domain.issue.entity.IssueSuggestion;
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
public class IssueDetailReader {
	private final IssueGroupRepository groups;
	private final ReportContentRepository contents;
	private final BodyJson bodyJson;

	IssueGroupDetailResponse read(IssueGroup group, JsonNode raw, Set<AnalysisAreaCode> completed) {
		var index = group.getSourceIndex();
		if (index == null || !raw.path(index).has("issues")) {
			throw new IssueException(IssueErrorCode.ISSUE_DETAIL_UNAVAILABLE);
		}
		var source = raw.get(index);
		boolean allAreasVisible = allAreasVisible(source, completed);
		if (!source.has("suggestion")) {
			throw new IssueException(IssueErrorCode.ISSUE_DETAIL_UNAVAILABLE);
		}
		var details = loadDetails(List.of(group.getId()), completed);
		return details.response(group, () -> originalTarget(group), allAreasVisible);
	}

	public List<IssueGroupDetailResponse> readReport(ReportAnalysis analysis) {
		var raw = analysis.getAiIssueGroups();
		if (raw == null || !raw.isArray()) {
			throw new IssueException(IssueErrorCode.ISSUE_DETAIL_UNAVAILABLE);
		}
		if (raw.isEmpty()) {
			return List.of();
		}
		var areas = EnumSet.allOf(AnalysisAreaCode.class);
		var cards = SnapshotCards.read(raw, () -> analysis.getContent().getContent(), areas,
				() -> new IssueException(IssueErrorCode.ISSUE_DETAIL_UNAVAILABLE));
		var persisted = groups.findByReportAnalysisIdAndSourceIndexIsNotNull(analysis.getId());
		var byIndex = persisted.stream().collect(Collectors.toMap(IssueGroup::getSourceIndex, Function.identity()));
		if (byIndex.size() != cards.size()) {
			throw new IssueException(IssueErrorCode.ISSUE_DETAIL_UNAVAILABLE);
		}
		var details = loadDetails(persisted.stream().map(IssueGroup::getId).toList(), areas);
		return cards.stream()
				.sorted(SnapshotCards.Draft.DOCUMENT_ORDER)
				.map(card -> {
					var group = byIndex.get(card.index());
					if (group == null || !card.source().has("suggestion")) {
						throw new IssueException(IssueErrorCode.ISSUE_DETAIL_UNAVAILABLE);
					}
					return details.response(group, card::target, true);
				})
				.toList();
	}

	private Details loadDetails(List<Long> groupIds, Set<AnalysisAreaCode> completed) {
		var evidence = groups.findEvidence(groupIds, completed)
				.stream()
				.collect(Collectors.groupingBy(e -> e.getIssue().getId(),
						Collectors.mapping(Evidence::from, Collectors.toList())));
		var findings = groups.findIssues(groupIds, completed)
				.stream()
				.collect(Collectors.groupingBy(issue -> issue.getIssueGroup().getId(), Collectors.mapping(
						issue -> Finding.from(issue, evidence.getOrDefault(issue.getId(), List.of())),
						Collectors.toList())));
		var suggestions = groups.findSuggestions(groupIds)
				.stream()
				.collect(Collectors.toMap(s -> s.getIssueGroup().getId(), Function.identity()));
		return new Details(findings, suggestions);
	}

	private record Details(
		Map<Long, List<Finding>> findings,
		Map<Long, IssueSuggestion> suggestions
	) {
		IssueGroupDetailResponse
				response(IssueGroup group, Supplier<DocumentTargets.Target> originalTarget, boolean allAreasVisible) {
			var issues = findings.get(group.getId());
			if (issues == null) {
				throw new IssueException(IssueErrorCode.ISSUE_DETAIL_UNAVAILABLE);
			}
			// 수정안은 문장 전체에 적용되므로 숨긴 이슈가 있으면 함께 제외한다.
			var suggestion =
					group.getScope() == IssueScope.SENTENCE && allAreasVisible ? suggestions.get(group.getId()) : null;
			var target = group.getScope() == IssueScope.DOCUMENT ? null : originalTarget.get();
			return new IssueGroupDetailResponse(group.getId(), group.getReportAnalysis().getId(), group.getScope(),
					target == null ? null : target.originalText(), target == null ? null : target.location(),
					target == null ? List.of() : target.highlights(), issues,
					suggestion == null ? null : Suggestion.from(suggestion));
		}
	}

	// 부분 실패 시 숨긴 영역의 이슈는 DB 행이 없을 수도 있어, 카드에 포함된 전체 영역은 AI 원본에서 읽는다.
	private boolean allAreasVisible(JsonNode source, Set<AnalysisAreaCode> completed) {
		if (completed.size() == AnalysisAreaCode.values().length) {
			return true;
		}
		var cardAreas = source.path("issues")
				.values()
				.stream()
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
