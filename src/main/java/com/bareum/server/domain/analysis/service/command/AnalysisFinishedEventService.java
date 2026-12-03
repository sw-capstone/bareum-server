package com.bareum.server.domain.analysis.service.command;

import java.time.Clock;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.UUID;
import java.util.function.Function;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.bareum.server.domain.analysis.entity.ReportAnalysis;
import com.bareum.server.domain.analysis.entity.ReportAnalysisAreaResult;
import com.bareum.server.domain.analysis.entity.ReportAnalysisStep;
import com.bareum.server.domain.analysis.enums.AnalysisAreaCode;
import com.bareum.server.domain.analysis.enums.AnalysisStepCode;
import com.bareum.server.domain.analysis.exception.AnalysisErrorCode;
import com.bareum.server.domain.analysis.exception.AnalysisException;
import com.bareum.server.domain.analysis.progress.AnalysisFinishedSnapshot;
import com.bareum.server.domain.analysis.progress.AnalysisProgressChanged;
import com.bareum.server.domain.analysis.repository.AnalysisDispatchUpdateRepository;
import com.bareum.server.domain.analysis.repository.ReportAnalysisAreaResultRepository;
import com.bareum.server.domain.analysis.repository.ReportAnalysisRepository;
import com.bareum.server.domain.analysis.repository.ReportAnalysisStepRepository;
import com.bareum.server.domain.issue.service.IssueGroupService;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class AnalysisFinishedEventService {
	private final ApplicationEventPublisher events;
	private final ReportAnalysisRepository reportAnalysisRepository;
	private final ReportAnalysisStepRepository reportAnalysisStepRepository;
	private final ReportAnalysisAreaResultRepository reportAnalysisAreaResultRepository;
	private final AnalysisDispatchUpdateRepository analysisDispatchUpdateRepository;
	private final Clock clock;
	private final IssueGroupService issueGroups;

	// 종료 알림 접수
	@Transactional
	public void receive(long analysisId, UUID eventId, AnalysisFinishedSnapshot snapshot) {
		snapshot.validateFor(analysisId);
		var analysis = reportAnalysisRepository.findForProgressUpdate(analysisId)
				.orElseThrow(() -> new AnalysisException(AnalysisErrorCode.ANALYSIS_NOT_FOUND));
		if (reportAnalysisRepository.recordProgressEventIfNew(analysisId, eventId) == 0
				|| !analysis.isAwaitingAiResult()) {
			return;
		}
		applySnapshot(analysis, snapshot);
		analysisDispatchUpdateRepository.removeFinishedDispatch(analysisId);
	}

	void applySnapshot(ReportAnalysis analysis, AnalysisFinishedSnapshot snapshot) {
		long analysisId = analysis.getId();
		var steps = new EnumMap<AnalysisStepCode, ReportAnalysisStep>(AnalysisStepCode.class);
		reportAnalysisStepRepository.findActiveSteps(analysisId).forEach(step -> steps.put(step.getStepCode(), step));
		if (steps.isEmpty() && !analysis.isVisible()) {
			throw new AnalysisException(AnalysisErrorCode.ANALYSIS_NOT_FOUND);
		}
		if (steps.size() != AnalysisStepCode.values().length) {
			throw new AnalysisException(AnalysisErrorCode.ANALYSIS_STEPS_INCOMPLETE);
		}
		analysis.recordStepProgress(snapshot.firstObservedAt());
		for (var progress : snapshot.steps()) {
			steps.get(progress.stepCode()).applyProgress(progress);
		}
		saveResult(analysis, snapshot);
		var generation = steps.get(AnalysisStepCode.REPORT_GENERATION);
		// 접수 확인이 늦었으면 AI가 Spring의 PROCESSING 전환보다 먼저 검사를 마쳤을 수 있다.
		var finishedAt = snapshot.finishedAt().isBefore(analysis.getStartedAt()) ? analysis.getStartedAt()
				: snapshot.finishedAt();
		switch (snapshot.status()) {
			case SUCCEEDED -> {
				var now = clock.instant();
				generation.start(now.isBefore(finishedAt) ? finishedAt : now);
			}
			case FAILED -> {
				generation.skip(finishedAt);
				analysis.fail(snapshot.failureCode(), snapshot.failureReason(), finishedAt);
			}
			case PARTIAL_FAILED -> {
				generation.skip(finishedAt);
				analysis.finishPartiallyFailed(snapshot.failureCode(), snapshot.failureReason(), finishedAt);
			}
			case CANCELLED -> {
				generation.cancel(finishedAt);
				analysis.cancel(finishedAt);
			}
		}
		events.publishEvent(new AnalysisProgressChanged(analysis));
	}

	private void saveResult(ReportAnalysis analysis, AnalysisFinishedSnapshot snapshot) {
		var result = snapshot.result();
		if (result == null || snapshot.status() == AnalysisFinishedSnapshot.Status.CANCELLED) {
			analysis.recordAiCompletion(snapshot.finishedAt(), null, null);
			return;
		}
		var areaForIssue = saveAreaResults(analysis, snapshot);
		issueGroups.register(analysis, result.issueGroups(), areaForIssue);
		analysis.recordAiCompletion(snapshot.finishedAt(), result.issueGroups(), result.validationCoverage());
		if (result.totalScore() != null) {
			analysis.recordScore(result.totalScore());
		}
	}

	private Function<AnalysisAreaCode, ReportAnalysisAreaResult> saveAreaResults(
		ReportAnalysis analysis,
		AnalysisFinishedSnapshot snapshot
	) {
		var areas = new EnumMap<AnalysisAreaCode, ReportAnalysisAreaResult>(AnalysisAreaCode.class);
		for (var area : snapshot.result().areaResults()) {
			var detail = area.resultDetail();
			var row = ReportAnalysisAreaResult.create(analysis, area.deductionScore(), area.areaCode(),
					detail == null || detail.isNull() ? null : detail);
			areas.put(area.areaCode(), reportAnalysisAreaResultRepository.save(row));
		}
		var started = EnumSet.noneOf(AnalysisStepCode.class);
		snapshot.steps()
				.stream()
				.filter(step -> step.startedAt() != null)
				.forEach(step -> started.add(step.stepCode()));
		return code -> {
			if (!started.contains(AnalysisStepCode.valueOf(code.name()))) {
				return null;
			}
			// 부분 결과에 이슈만 남은 검사 영역은 감점과 상세 결과를 비운 채 연결한다.
			return areas.computeIfAbsent(code, missing -> reportAnalysisAreaResultRepository.save(
					ReportAnalysisAreaResult.create(analysis, null, missing, null)));
		};
	}
}
