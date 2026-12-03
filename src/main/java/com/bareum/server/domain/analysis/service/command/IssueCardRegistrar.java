package com.bareum.server.domain.analysis.service.command;

import java.util.function.Function;

import com.bareum.server.domain.analysis.entity.ReportAnalysis;
import com.bareum.server.domain.analysis.entity.ReportAnalysisAreaResult;
import com.bareum.server.domain.analysis.enums.AnalysisAreaCode;

import tools.jackson.databind.JsonNode;

/**
 * AI 종료 결과의 이슈 카드를 저장한다. 구현은 이슈 도메인이 맡고, 분석 도메인은 이 계약만 안다.
 * 종료 콜백과 상태 복구가 분석 행을 잠근 같은 트랜잭션 안에서 한 번만 호출하며,
 * 형식이 잘못되면 예외를 던져 종료 결과 전체를 롤백한다.
 */
public interface IssueCardRegistrar {
	void register(
		ReportAnalysis analysis,
		JsonNode issueGroups,
		Function<AnalysisAreaCode, ReportAnalysisAreaResult> areaForIssue
	);
}
