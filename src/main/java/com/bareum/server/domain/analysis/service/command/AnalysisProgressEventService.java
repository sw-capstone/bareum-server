package com.bareum.server.domain.analysis.service.command;

import java.time.Clock;
import java.time.Duration;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.bareum.server.domain.analysis.enums.AnalysisStatus;
import com.bareum.server.domain.analysis.exception.AnalysisErrorCode;
import com.bareum.server.domain.analysis.exception.AnalysisException;
import com.bareum.server.domain.analysis.progress.StepProgress;
import com.bareum.server.domain.analysis.repository.AnalysisDispatchUpdateRepository;
import com.bareum.server.domain.analysis.repository.AnalysisProgressEventRepository;
import com.bareum.server.domain.analysis.repository.ReportAnalysisRepository;
import com.bareum.server.domain.analysis.repository.ReportAnalysisStepRepository;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class AnalysisProgressEventService {
	private final ReportAnalysisRepository reportAnalysisRepository;
	private final ReportAnalysisStepRepository reportAnalysisStepRepository;
	private final AnalysisProgressEventRepository analysisProgressEventRepository;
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
		if (!analysisProgressEventRepository.recordIfNew(analysisId, eventId)) {
			return;
		}
		if (analysis.getStatus() != AnalysisStatus.PENDING && analysis.getStatus() != AnalysisStatus.PROCESSING) {
			return;
		}
		var step = reportAnalysisStepRepository.findActiveReportStep(analysisId, progress.stepCode())
				.orElseThrow(() -> new AnalysisException(AnalysisErrorCode.ANALYSIS_NOT_FOUND));
		if (!step.applyProgress(progress)) {
			return;
		}
		var now = clock.instant();
		analysis.recordStepProgress(progress.firstObservedAt());
		// TODO(ANALYSIS-002) 진행 상태 변경 이벤트를 발행하고, 커밋 후 리스너에서 이 분석의 롱 폴링 대기 요청을 깨운다.
		if (analysisDispatchUpdateRepository.scheduleProgressCheck(analysisId, now.plus(progressCheckDelay)) != 1) {
			throw new IllegalStateException("분석 진행 확인을 예약할 전송 작업이 없습니다.");
		}
	}
}
