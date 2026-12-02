package com.bareum.server.domain.analysis.dispatch;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import org.springframework.scheduling.annotation.Scheduled;

import com.bareum.server.domain.analysis.dispatch.AnalysisAiClient.Outcome;
import com.bareum.server.domain.analysis.dispatch.AnalysisAiClient.Reply;
import com.bareum.server.domain.analysis.repository.AnalysisDispatchRepository;
import com.bareum.server.domain.analysis.repository.AnalysisDispatchRepository.Job;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@RequiredArgsConstructor
class AnalysisDispatchWorker {
	private static final int MAX_SUBMIT_ROUNDS = 4;
	private static final Duration PROGRESS_CHECK_DELAY = Duration.ofMinutes(5);

	private final AnalysisDispatchRepository analysisDispatchRepository;
	private final AnalysisAiClient analysisAiClient;
	private final Clock clock;
	private final Duration duration;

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
		if (job.attempt() > MAX_SUBMIT_ROUNDS + 1) {
			review(job, "ACCEPTANCE_UNCONFIRMED");
			return true;
		}
		if (job.verifyFirst()) {
			var receipt = analysisAiClient.check(job.analysisId());
			if (receipt.outcome() != Outcome.NOT_ACCEPTED) {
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
		switch (reply.outcome()) {
			case ACCEPTED -> analysisDispatchRepository.accepted(job, now, now.plus(PROGRESS_CHECK_DELAY));
			case FINISHED -> analysisDispatchRepository.accepted(job, now, now);
			case REVIEW -> review(job, reply.error());
			case RETRY -> {
				if (job.attempt() > MAX_SUBMIT_ROUNDS) {
					review(job, reply.error());
					return;
				}
				int delaySeconds = switch (job.attempt()) {
					case 1 -> 1;
					case 2 -> 2;
					default -> 4;
				};
				Instant next = now.plusSeconds(delaySeconds);
				if (reply.retryAfter() != null && reply.retryAfter().isAfter(next)) {
					next = reply.retryAfter();
				}
				analysisDispatchRepository.retry(job, next, reply.error());
			}
			case NOT_ACCEPTED -> throw new IllegalStateException("미접수 응답은 전송 여부를 결정할 때 처리합니다.");
		}
	}

	private void review(Job job, String error) {
		if (analysisDispatchRepository.requireReview(job, clock.instant(), error)) {
			log.warn("AI 분석 접수 확인 필요 analysisId={} reason={}", job.analysisId(), error);
		}
	}
}
