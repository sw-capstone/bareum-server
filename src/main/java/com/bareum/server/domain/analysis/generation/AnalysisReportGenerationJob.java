package com.bareum.server.domain.analysis.generation;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.function.Consumer;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;

import com.bareum.server.domain.analysis.entity.ReportAnalysisStep;
import com.bareum.server.domain.analysis.enums.AnalysisStatus;
import com.bareum.server.domain.analysis.enums.AnalysisStepCode;
import com.bareum.server.domain.analysis.enums.AnalysisStepStatus;
import com.bareum.server.domain.analysis.progress.AnalysisProgressChanged;
import com.bareum.server.domain.analysis.repository.AnalysisResultReportRepository;
import com.bareum.server.domain.analysis.repository.ReportAnalysisRepository;
import com.bareum.server.domain.analysis.repository.ReportAnalysisStepRepository;
import com.bareum.server.domain.analysis.repository.ReportAnalysisStepRepository.GenerationAttempt;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@RequiredArgsConstructor
public class AnalysisReportGenerationJob {
	private final ApplicationEventPublisher events;
	private final ReportAnalysisRepository reportAnalysisRepository;
	private final ReportAnalysisStepRepository reportAnalysisStepRepository;
	private final AnalysisResultReportRepository analysisResultReportRepository;
	private final TransactionTemplate transactionTemplate;
	private final Clock clock;

	@Scheduled(fixedDelayString = "${analysis.report-generation.poll-delay}",
		scheduler = "analysisReportGenerationScheduler")
	public void generateNext() {
		reportAnalysisStepRepository.findNextReportGeneration().ifPresent(this::generate);
	}

	private void generate(GenerationAttempt attempt) {
		try {
			inCurrentAttempt(attempt, step -> {
				var analysis = step.getReportAnalysis();
				String summary = "종합 점수 %s점, 지적 묶음 %d건.".formatted(analysis.getTotalScore().toPlainString(),
						analysis.getAiIssueGroups().size());
				var report = step.completeReportGeneration(attempt.getRetryCount(), summary, generationTime(step));
				analysisResultReportRepository.save(report);
			});
		} catch (DataAccessException failure) {
			log.warn("분석 결과 리포트 저장 실패 analysisId={} retryCount={}", attempt.getAnalysisId(), attempt.getRetryCount(),
					failure);
			boolean retry = attempt.getRetryCount() == 0 && (failure instanceof TransientDataAccessException
					|| failure instanceof RecoverableDataAccessException
					|| failure instanceof DataAccessResourceFailureException);
			inCurrentAttempt(attempt, step -> {
				if (retry) {
					step.retryReportGeneration(generationTime(step));
				} else {
					step.failReportGeneration(attempt.getRetryCount(), "REPORT_GENERATION_FAILED",
							"결과 리포트를 저장하지 못했습니다.", generationTime(step));
				}
			});
		}
	}

	private void inCurrentAttempt(GenerationAttempt attempt, Consumer<ReportAnalysisStep> operation) {
		transactionTemplate.executeWithoutResult(transaction -> {
			var analysis = reportAnalysisRepository.findForProgressUpdate(attempt.getAnalysisId());
			if (analysis.isEmpty() || analysis.get().getStatus() != AnalysisStatus.PROCESSING) {
				return;
			}
			reportAnalysisStepRepository
					.findActiveReportStep(attempt.getAnalysisId(), AnalysisStepCode.REPORT_GENERATION)
					.filter(step -> step.getStatus() == AnalysisStepStatus.PROCESSING
							&& step.getRetryCount() == attempt.getRetryCount()
							&& Objects.equals(step.getGenerationRequestKey(), attempt.getGenerationRequestKey()))
					.ifPresent(step -> {
						operation.accept(step);
						step.getReportAnalysis().advanceProgressVersion();
						events.publishEvent(new AnalysisProgressChanged(step.getReportAnalysis()));
					});
		});
	}

	private Instant generationTime(ReportAnalysisStep step) {
		var now = clock.instant();
		return now.isBefore(step.getStartedAt()) ? step.getStartedAt() : now;
	}
}
