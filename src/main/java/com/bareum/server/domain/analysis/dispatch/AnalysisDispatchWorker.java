package com.bareum.server.domain.analysis.dispatch;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import org.springframework.scheduling.annotation.Scheduled;

import com.bareum.server.domain.analysis.dispatch.AnalysisAiClient.Finished;
import com.bareum.server.domain.analysis.dispatch.AnalysisAiClient.Progress;
import com.bareum.server.domain.analysis.dispatch.AnalysisAiClient.Receipt;
import com.bareum.server.domain.analysis.dispatch.AnalysisAiClient.Reply;
import com.bareum.server.domain.analysis.dispatch.AnalysisAiClient.Retry;
import com.bareum.server.domain.analysis.dispatch.AnalysisAiClient.Review;
import com.bareum.server.domain.analysis.enums.AnalysisDispatchAction;
import com.bareum.server.domain.analysis.exception.AnalysisErrorCode;
import com.bareum.server.domain.analysis.exception.AnalysisException;
import com.bareum.server.domain.analysis.repository.AnalysisDispatchRepository;
import com.bareum.server.domain.analysis.repository.AnalysisDispatchRepository.Job;
import com.bareum.server.domain.analysis.service.command.AnalysisStatusRecoveryService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@RequiredArgsConstructor
class AnalysisDispatchWorker {
	private static final int MAX_SUBMIT_ROUNDS = 4;

	private final AnalysisDispatchRepository analysisDispatchRepository;
	private final AnalysisAiClient analysisAiClient;
	private final AnalysisStatusRecoveryService recovery;
	private final Clock clock;
	private final Duration duration;
	private final Duration progressCheckDelay;

	// 처리할 작업이 있는 동안 워커를 돌린다.
	@Scheduled(fixedDelayString = "${analysis.dispatch.poll-delay:1s}",
		initialDelayString = "${analysis.dispatch.poll-delay:1s}",
		scheduler = "analysisDispatchScheduler")
	public void poll() throws InterruptedException {
		while (!Thread.currentThread().isInterrupted() && runOnce()) {
			// 다음 시각이 아직 오지 않은 작업은 DB에 남겨 두고 다른 보고서를 전송한다.
		}
	}

	// Job 한 건 처리
	boolean runOnce() throws InterruptedException {
		Instant now = clock.instant();
		var claimed = analysisDispatchRepository.claim(now, now.plus(duration)); // 작업 선점
		if (claimed.isEmpty()) {
			return false;
		}
		Job job = claimed.get();
		if (job.action() == AnalysisDispatchAction.CHECK_PROGRESS) {
			apply(job, analysisAiClient.check(job.analysisId()));
			return true;
		}
		if (job.attempt() > MAX_SUBMIT_ROUNDS + 1) {
			review(job, "ACCEPTANCE_UNCONFIRMED");
			return true;
		}
		if (job.action() == AnalysisDispatchAction.CHECK_ACCEPTANCE) {
			var receipt = analysisAiClient.check(job.analysisId());
			if (receipt != Receipt.NOT_ACCEPTED) {
				apply(job, receipt);
				return true;
			}
		}
		if (job.attempt() > MAX_SUBMIT_ROUNDS) {
			review(job, "SUBMIT_ATTEMPTS_EXHAUSTED");
			return true;
		}
		var payload = analysisDispatchRepository.submission(job);
		if (payload.isPresent()) {
			apply(job, analysisAiClient.submit(payload.get()));
		}
		return true;
	}

	private void apply(Job job, Reply reply) {
		Instant now = clock.instant();
		try {
			switch (reply) {
				case Receipt.ACCEPTED -> analysisDispatchRepository.accepted(job, now, now.plus(progressCheckDelay));
				case Receipt.NOT_ACCEPTED -> review(job, "ACCEPTED_ANALYSIS_NOT_FOUND");
				case Progress progress ->
					recovery.restoreProgress(job, progress.steps(), now, now.plus(progressCheckDelay));
				case Finished finished -> recovery.restoreFinished(job, finished.snapshot());
				case Review review -> review(job, review.error());
				case Retry retry -> retry(job, retry, now);
			}
		} catch (AnalysisException failure) {
			if (failure.getBaseErrorCode() == AnalysisErrorCode.ANALYSIS_STEPS_INCOMPLETE) {
				throw failure;
			}
			review(job, "INCONSISTENT_AI_STATUS");
		}
	}

	private void retry(Job job, Retry retry, Instant now) {
		Instant next;
		if (job.action() == AnalysisDispatchAction.CHECK_PROGRESS) {
			next = now.plus(progressCheckDelay);
		} else {
			if (job.attempt() > MAX_SUBMIT_ROUNDS) {
				review(job, retry.error());
				return;
			}
			int seconds = switch (job.attempt()) {
				case 1 -> 1;
				case 2 -> 2;
				default -> 4;
			};
			next = now.plusSeconds(seconds);
		}
		if (retry.retryAfter() != null && retry.retryAfter().isAfter(next)) {
			next = retry.retryAfter();
		}
		analysisDispatchRepository.retry(job, next, retry.error());
	}

	private void review(Job job, String error) {
		if (analysisDispatchRepository.requireReview(job, clock.instant(), error)) {
			log.warn("AI 분석 상태 확인 필요 analysisId={} reason={}", job.analysisId(), error);
		}
	}
}
