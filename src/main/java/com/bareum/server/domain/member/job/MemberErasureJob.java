package com.bareum.server.domain.member.job;

import java.time.Clock;
import java.time.Duration;

import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;

import com.bareum.server.domain.member.repository.MemberErasureRepository;
import com.bareum.server.domain.member.service.MemberErasureService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@RequiredArgsConstructor
public class MemberErasureJob {
	private static final Duration OVERDUE_AFTER = Duration.ofHours(24);
	private final Clock clock;
	private final MemberErasureRepository erasures;
	private final MemberErasureService service;

	@Scheduled(fixedDelayString = "${report.intake.source-cleanup-interval-ms:600000}",
		initialDelay = 0,
		scheduler = "reportIntakeScheduler")
	public void purge() {
		long afterId = 0;
		while (true) {
			var pending = erasures.pendingAfter(afterId, PageRequest.of(0, 100));
			if (pending.isEmpty())
				return;
			for (var erasure : pending) {
				long id = erasure.getMemberId();
				try {
					// 트랜잭션 커밋이 완료된 경우에만 완료로 기록한다. 개인정보는 남기지 않는다.
					if (service.purge(id)) {
						log.info("Member erasure completed: memberId={}", id);
						continue;
					}
				} catch (RuntimeException failure) {
					log.warn("Member erasure pending: memberId={}, reason={}", id, failure.getClass().getSimpleName());
				}
				if (!clock.instant().isBefore(erasure.getRequestedAt().plus(OVERDUE_AFTER)))
					log.error("Member erasure overdue: memberId={}, requestedAt={}", id, erasure.getRequestedAt());
			}
			afterId = pending.getLast().getMemberId();
		}
	}
}
