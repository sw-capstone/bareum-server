package com.bareum.server.domain.analysis.service.command;

import java.time.Instant;
import java.util.EnumMap;
import java.util.List;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.bareum.server.domain.analysis.entity.ReportAnalysisStep;
import com.bareum.server.domain.analysis.enums.AnalysisDispatchAction;
import com.bareum.server.domain.analysis.enums.AnalysisStatus;
import com.bareum.server.domain.analysis.enums.AnalysisStepCode;
import com.bareum.server.domain.analysis.exception.AnalysisErrorCode;
import com.bareum.server.domain.analysis.exception.AnalysisException;
import com.bareum.server.domain.analysis.progress.AnalysisFinishedSnapshot;
import com.bareum.server.domain.analysis.progress.AnalysisProgressChanged;
import com.bareum.server.domain.analysis.progress.StepProgress;
import com.bareum.server.domain.analysis.repository.AnalysisDispatchRepository.Job;
import com.bareum.server.domain.analysis.repository.AnalysisDispatchUpdateRepository;
import com.bareum.server.domain.analysis.repository.ReportAnalysisRepository;
import com.bareum.server.domain.analysis.repository.ReportAnalysisStepRepository;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class AnalysisStatusRecoveryService {
	private final ApplicationEventPublisher events;
	private final ReportAnalysisRepository analyses;
	private final ReportAnalysisStepRepository steps;
	private final AnalysisDispatchUpdateRepository dispatch;
	private final AnalysisFinishedEventService finishedEvents;

	@Transactional
	public void restoreProgress(Job job, List<StepProgress> observed, Instant now, Instant nextCheck) {
		// 콜백과 동일한 순서로 분석 행을 잠근 뒤 선점 토큰을 소비한다.
		var owned = analyses.findForProgressUpdate(job.analysisId());
		if (owned.isEmpty() || dispatch.finishClaim(job.analysisId(), job.token(), job.claimedAction(),
				AnalysisDispatchAction.CHECK_PROGRESS, nextCheck, null) == 0) {
			return;
		}
		var analysis = owned.get();
		if (observed.isEmpty()) {
			if (analysis.getStatus() == AnalysisStatus.PENDING) {
				analysis.start(now);
				events.publishEvent(new AnalysisProgressChanged(analysis));
			}
			return;
		}
		var stored = new EnumMap<AnalysisStepCode, ReportAnalysisStep>(AnalysisStepCode.class);
		steps.findActiveSteps(job.analysisId()).forEach(step -> stored.put(step.getStepCode(), step));
		Instant firstChange = null;
		for (var progress : observed) {
			var step = stored.get(progress.stepCode());
			if (step == null) {
				throw new AnalysisException(AnalysisErrorCode.ANALYSIS_STEPS_INCOMPLETE);
			}
			if (step.applyProgress(progress)
					&& (firstChange == null || progress.firstObservedAt().isBefore(firstChange))) {
				firstChange = progress.firstObservedAt();
			}
		}
		if (firstChange != null) {
			analysis.recordStepProgress(firstChange);
			events.publishEvent(new AnalysisProgressChanged(analysis));
		}
	}

	@Transactional
	public void restoreFinished(Job job, AnalysisFinishedSnapshot snapshot) {
		var analysis = analyses.findForProgressUpdate(job.analysisId());
		if (analysis.isPresent() && analysis.get().isAwaitingAiResult()
				&& dispatch.removeFinishedClaim(job.analysisId(), job.token()) == 1) {
			finishedEvents.applySnapshot(analysis.get(), snapshot);
		}
	}
}
