package com.bareum.server.domain.issue.service;

import java.util.EnumSet;
import java.util.function.Function;

import org.springframework.stereotype.Component;

import com.bareum.server.domain.analysis.entity.ReportAnalysis;
import com.bareum.server.domain.analysis.entity.ReportAnalysisAreaResult;
import com.bareum.server.domain.analysis.enums.AnalysisAreaCode;
import com.bareum.server.domain.analysis.exception.AnalysisErrorCode;
import com.bareum.server.domain.analysis.exception.AnalysisException;
import com.bareum.server.domain.analysis.service.command.IssueCardRegistrar;
import com.bareum.server.domain.issue.entity.IssueGroup;
import com.bareum.server.domain.issue.repository.IssueGroupRepository;
import com.bareum.server.domain.issue.snapshot.IssueCardDetailsV1;

import lombok.RequiredArgsConstructor;
import tools.jackson.databind.JsonNode;

// 종료 콜백과 복구 조회가 분석 행을 잠근 같은 트랜잭션 안에서 한 번만 호출한다.
@Component
@RequiredArgsConstructor
class IssueCardRegistration implements IssueCardRegistrar {
	private final IssueGroupRepository groups;
	private final IssueDetailWriter detailWriter;

	@Override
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
}
