package com.bareum.server.domain.analysis.service.command;

import java.time.Clock;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.bareum.server.domain.analysis.entity.ReportAnalysis;
import com.bareum.server.domain.analysis.enums.AnalysisStatus;
import com.bareum.server.domain.analysis.enums.AnalysisStepStatus;
import com.bareum.server.domain.analysis.exception.AnalysisErrorCode;
import com.bareum.server.domain.analysis.exception.AnalysisException;
import com.bareum.server.domain.analysis.progress.AnalysisProgressChanged;
import com.bareum.server.domain.analysis.repository.AnalysisDispatchUpdateRepository;
import com.bareum.server.domain.analysis.repository.AnalysisResultCleanupRepository;
import com.bareum.server.domain.analysis.repository.ReportAnalysisRepository;
import com.bareum.server.domain.analysis.repository.ReportAnalysisStepRepository;

import lombok.RequiredArgsConstructor;

@Service
@Transactional
@RequiredArgsConstructor
public class AnalysisRecordCommandService {
	private final ReportAnalysisRepository reportAnalysisRepository;
	private final ReportAnalysisStepRepository steps;
	private final AnalysisDispatchUpdateRepository dispatch;
	private final AnalysisResultCleanupRepository results;
	private final ApplicationEventPublisher events;
	private final Clock clock;

	public void cancel(long memberId, long analysisId) {
		var analysis = reportAnalysisRepository.findVisibleOwnedForUpdate(memberId, analysisId)
				.orElseThrow(() -> new AnalysisException(AnalysisErrorCode.ANALYSIS_NOT_FOUND));
		if (analysis.getStatus() == AnalysisStatus.CANCELLED) {
			return;
		}
		var stages = steps.findActiveSteps(analysisId);
		var cancelledAt = clock.instant();
		// AI가 보낸 시각이 서버보다 앞서 있어도 취소 시각이 기존 진행 이력보다 빠르지 않게 한다.
		if (analysis.getStartedAt() != null && analysis.getStartedAt().isAfter(cancelledAt)) {
			cancelledAt = analysis.getStartedAt();
		}
		for (var step : stages) {
			var lastChange = step.getFinishedAt() != null ? step.getFinishedAt() : step.getStartedAt();
			if (lastChange != null && lastChange.isAfter(cancelledAt)) {
				cancelledAt = lastChange;
			}
		}
		analysis.cancel(cancelledAt);
		for (var step : stages) {
			if (step.getStatus() == AnalysisStepStatus.PENDING || step.getStatus() == AnalysisStepStatus.PROCESSING) {
				step.cancel(cancelledAt);
			}
		}
		dispatch.removeFinishedDispatch(analysisId);
		results.deleteIssueGroups(analysisId);
		results.deleteAreaResults(analysisId);
		results.deleteResultReport(analysisId);
		analysis.advanceProgressVersion();
		events.publishEvent(new AnalysisProgressChanged(analysis));
	}

	public void delete(long memberId, long analysisId) {
		ReportAnalysis analysis = reportAnalysisRepository.findOwnedForUpdate(memberId, analysisId)
				.orElseThrow(() -> new AnalysisException(AnalysisErrorCode.ANALYSIS_NOT_FOUND));
		analysis.softDelete(clock.instant());
	}
}
