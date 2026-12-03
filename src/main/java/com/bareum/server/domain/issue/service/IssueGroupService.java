package com.bareum.server.domain.issue.service;

import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.bareum.server.domain.analysis.entity.ReportAnalysis;
import com.bareum.server.domain.analysis.enums.AnalysisAreaCode;
import com.bareum.server.domain.analysis.exception.AnalysisErrorCode;
import com.bareum.server.domain.analysis.exception.AnalysisException;
import com.bareum.server.domain.analysis.repository.ReportAnalysisRepository;
import com.bareum.server.domain.analysis.repository.ReportAnalysisStepRepository;
import com.bareum.server.domain.analysis.service.query.CompletedAreas;
import com.bareum.server.domain.issue.dto.IssueGroupDetailResponse;
import com.bareum.server.domain.issue.dto.IssueGroupListResponse;
import com.bareum.server.domain.issue.exception.IssueErrorCode;
import com.bareum.server.domain.issue.exception.IssueException;
import com.bareum.server.domain.issue.repository.IssueGroupRepository;

import lombok.RequiredArgsConstructor;
import tools.jackson.databind.JsonNode;

@Service
@RequiredArgsConstructor
public class IssueGroupService {
	private final IssueGroupRepository groups;
	private final IssueDetailReader detailReader;
	private final ReportAnalysisRepository analyses;
	private final ReportAnalysisStepRepository steps;

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public IssueGroupListResponse get(long memberId, long analysisId) {
		var analysis = analyses.findOwnedResult(memberId, analysisId)
				.orElseThrow(() -> new AnalysisException(AnalysisErrorCode.ANALYSIS_NOT_FOUND))
				.getAnalysis();
		var raw = availableSnapshot(analysis);
		if (raw.isEmpty()) {
			return new IssueGroupListResponse(analysisId, List.of());
		}
		var completed = completedAreas(analysis);
		var cards = SnapshotCards.read(raw, () -> analysis.getContent().getContent(), completed,
				() -> new IssueException(IssueErrorCode.ISSUE_CARDS_UNAVAILABLE));
		var ids = new HashMap<Integer, Long>();
		groups.findByReportAnalysisIdAndSourceIndexIsNotNull(analysisId)
				.forEach(group -> ids.put(group.getSourceIndex(), group.getId()));
		return new IssueGroupListResponse(analysisId, cards.stream()
				.filter(card -> !card.severities().isEmpty())
				.sorted(Comparator.comparingInt(SnapshotCards.Draft::order)
						.thenComparingInt(SnapshotCards.Draft::index))
				.map(card -> {
					var id = ids.get(card.index());
					if (id == null) {
						throw new IssueException(IssueErrorCode.ISSUE_CARDS_UNAVAILABLE);
					}
					return card.response(id);
				})
				.toList());
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public IssueGroupDetailResponse getDetail(long memberId, long groupId) {
		var group = groups.findOwnedGroup(memberId, groupId)
				.orElseThrow(() -> new IssueException(IssueErrorCode.ISSUE_GROUP_NOT_FOUND));
		var analysis = group.getReportAnalysis();
		return detailReader.read(group, availableSnapshot(analysis), completedAreas(analysis));
	}

	private JsonNode availableSnapshot(ReportAnalysis analysis) {
		var raw = analysis.getAiIssueGroups();
		if (!analysis.hasQueryableResult() || raw == null) {
			throw new AnalysisException(AnalysisErrorCode.ANALYSIS_RESULT_UNAVAILABLE);
		}
		return raw;
	}

	private EnumSet<AnalysisAreaCode> completedAreas(ReportAnalysis analysis) {
		return CompletedAreas.of(analysis.getStatus(), steps.findActiveSteps(analysis.getId()));
	}
}
