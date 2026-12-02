package com.bareum.server.domain.analysis.service.command;

import java.time.Clock;
import java.time.Duration;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.bareum.server.domain.analysis.exception.AnalysisErrorCode;
import com.bareum.server.domain.analysis.exception.AnalysisException;
import com.bareum.server.domain.analysis.progress.AnalysisProgressChanged;
import com.bareum.server.domain.analysis.progress.StepProgress;
import com.bareum.server.domain.analysis.repository.AnalysisDispatchUpdateRepository;
import com.bareum.server.domain.analysis.repository.ReportAnalysisRepository;
import com.bareum.server.domain.analysis.repository.ReportAnalysisStepRepository;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class AnalysisProgressEventService {
	private final ApplicationEventPublisher events;
	private final ReportAnalysisRepository reportAnalysisRepository;
	private final ReportAnalysisStepRepository reportAnalysisStepRepository;
	private final AnalysisDispatchUpdateRepository analysisDispatchUpdateRepository;
	private final Clock clock;
	private Duration progressCheckDelay;

	@Value("${analysis.dispatch.progress-check-delay}")
	void setProgressCheckDelay(Duration progressCheckDelay) {
		if (!progressCheckDelay.isPositive()) {
			throw new IllegalArgumentException("분석 진행 복구 조회 간격은 양수여야 합니다.");
		}
		this.progressCheckDelay = progressCheckDelay;
	}

	@Transactional
	public void receive(long analysisId, UUID eventId, StepProgress progress) {
		var analysis = reportAnalysisRepository.findForProgressUpdate(analysisId)
				.orElseThrow(() -> new AnalysisException(AnalysisErrorCode.ANALYSIS_NOT_FOUND));
		if (reportAnalysisRepository.recordProgressEventIfNew(analysisId, eventId) == 0) {
			return;
		}
		if (!analysis.isAwaitingAiResult()) {
			return;
		}
		var step = reportAnalysisStepRepository.findActiveReportStep(analysisId, progress.stepCode())
				.orElseThrow(() -> new AnalysisException(analysis.isVisible()
						? AnalysisErrorCode.ANALYSIS_STEPS_INCOMPLETE : AnalysisErrorCode.ANALYSIS_NOT_FOUND));
		if (!step.applyProgress(progress)) {
			return;
		}
		var now = clock.instant();
		analysis.recordStepProgress(progress.firstObservedAt());
		events.publishEvent(new AnalysisProgressChanged(analysis));
		if (analysisDispatchUpdateRepository.scheduleProgressCheck(analysisId, now.plus(progressCheckDelay)) != 1) {
			throw new AnalysisException(AnalysisErrorCode.ANALYSIS_DISPATCH_MISSING);
		}
	}
}
