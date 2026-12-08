package com.bareum.server.domain.analysis.service.query;

import java.util.Collection;
import java.util.EnumSet;

import com.bareum.server.domain.analysis.entity.ReportAnalysisStep;
import com.bareum.server.domain.analysis.enums.AnalysisAreaCode;
import com.bareum.server.domain.analysis.enums.AnalysisStatus;
import com.bareum.server.domain.analysis.enums.AnalysisStepCode;
import com.bareum.server.domain.analysis.enums.AnalysisStepStatus;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/**
 * 결과 화면에 보여 줄 검사 영역. 부분 실패나 실패면 성공한 영역만, 그 외에는 네 영역 모두다.
 * 심각도 집계와 이슈 카드 목록·상세가 같은 기준을 쓴다.
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class CompletedAreas {
	public static EnumSet<AnalysisAreaCode> of(AnalysisStatus status, Collection<ReportAnalysisStep> steps) {
		var completed = EnumSet.allOf(AnalysisAreaCode.class);
		if (status == AnalysisStatus.PARTIAL_FAILED || status == AnalysisStatus.FAILED) {
			var succeeded = EnumSet.noneOf(AnalysisStepCode.class);
			steps.stream()
					.filter(step -> step.getStatus() == AnalysisStepStatus.SUCCEEDED)
					.forEach(step -> succeeded.add(step.getStepCode()));
			completed.removeIf(area -> !succeeded.contains(AnalysisStepCode.valueOf(area.name())));
		}
		return completed;
	}
}
