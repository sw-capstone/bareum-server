package com.bareum.server.domain.issue.service;

import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.function.Function;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.bareum.server.domain.analysis.entity.ReportAnalysis;
import com.bareum.server.domain.analysis.entity.ReportAnalysisAreaResult;
import com.bareum.server.domain.analysis.enums.AnalysisAreaCode;
import com.bareum.server.domain.analysis.enums.AnalysisStatus;
import com.bareum.server.domain.analysis.enums.AnalysisStepCode;
import com.bareum.server.domain.analysis.enums.AnalysisStepStatus;
import com.bareum.server.domain.analysis.exception.AnalysisErrorCode;
import com.bareum.server.domain.analysis.exception.AnalysisException;
import com.bareum.server.domain.analysis.repository.ReportAnalysisRepository;
import com.bareum.server.domain.analysis.repository.ReportAnalysisStepRepository;
import com.bareum.server.domain.issue.dto.IssueGroupDetailResponse;
import com.bareum.server.domain.issue.dto.IssueGroupListResponse;
import com.bareum.server.domain.issue.entity.IssueGroup;
import com.bareum.server.domain.issue.exception.IssueErrorCode;
import com.bareum.server.domain.issue.exception.IssueException;
import com.bareum.server.domain.issue.repository.IssueGroupRepository;
import com.bareum.server.domain.issue.snapshot.IssueCardDetailsV1;

import lombok.RequiredArgsConstructor;
import tools.jackson.databind.JsonNode;

@Service
@RequiredArgsConstructor
public class IssueGroupService {
	private final IssueGroupRepository groups;
	private final IssueDetailWriter detailWriter;
	private final IssueDetailReader detailReader;
	private final ReportAnalysisRepository analyses;
	private final ReportAnalysisStepRepository steps;

	// 종료 콜백과 복구 조회가 분석 행을 잠근 같은 트랜잭션 안에서 한 번만 호출한다.
	public void register(
		ReportAnalysis analysis,
		JsonNode raw,
		Function<AnalysisAreaCode, ReportAnalysisAreaResult> areaForIssue
	) {
		// 이전 계약은 카드 내부 형식을 지정하지 않았다. 원래 분석 결과는 계속 수신한다.
		if (raw.values().stream().noneMatch(group -> group.has("scope"))) {
			return;
		}
		var cards = SnapshotCards.read(raw, () -> analysis.getContent().getContent(),
				EnumSet.allOf(AnalysisAreaCode.class),
				() -> new AnalysisException(AnalysisErrorCode.INVALID_FINISHED_SNAPSHOT));
		// null도 상세 형식의 유효한 수정안 값이다. 키를 생략한 카드는 기존 목록 형식이다.
		boolean detailed = raw.get(0).has("suggestion");
		if (raw.values().stream().anyMatch(group -> group.has("suggestion") != detailed)) {
			throw new AnalysisException(AnalysisErrorCode.INVALID_FINISHED_SNAPSHOT);
		}
		for (var card : cards) {
			String targetId = card.target() == null ? null : card.target().location().targetId().toString();
			var group = groups.save(IssueGroup.fromSnapshot(analysis, card.scope(), targetId, card.index()));
			if (detailed) {
				var details = IssueCardDetailsV1.read(group.getScope(), card.fragments());
				detailWriter.save(group, details, areaForIssue);
			}
		}
	}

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
		if (analysis.getStatus() == AnalysisStatus.PENDING || analysis.getStatus() == AnalysisStatus.CANCELLED
				|| raw == null) {
			throw new AnalysisException(AnalysisErrorCode.ANALYSIS_RESULT_UNAVAILABLE);
		}
		return raw;
	}

	private EnumSet<AnalysisAreaCode> completedAreas(ReportAnalysis analysis) {
		var completed = EnumSet.allOf(AnalysisAreaCode.class);
		if (analysis.getStatus() == AnalysisStatus.PARTIAL_FAILED || analysis.getStatus() == AnalysisStatus.FAILED) {
			var succeeded = EnumSet.noneOf(AnalysisStepCode.class);
			steps.findActiveSteps(analysis.getId())
					.stream()
					.filter(step -> step.getStatus() == AnalysisStepStatus.SUCCEEDED)
					.forEach(step -> succeeded.add(step.getStepCode()));
			completed.removeIf(area -> !succeeded.contains(AnalysisStepCode.valueOf(area.name())));
		}
		return completed;
	}
}
