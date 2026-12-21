package com.bareum.server.domain.member;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;

import com.bareum.server.domain.member.entity.MemberErasure;
import com.bareum.server.domain.member.job.MemberErasureJob;
import com.bareum.server.domain.member.repository.MemberErasureRepository;
import com.bareum.server.domain.member.service.MemberErasureService;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

class MemberErasureJobTests {
	@Test
	void logsAnErrorOnlyForOverdueErasureStillPendingAfterRetry() {
		Instant now = Instant.parse("2026-12-17T12:00:00Z");
		Instant cutoff = now.minusSeconds(86400);
		var erasures = mock(MemberErasureRepository.class);
		var service = mock(MemberErasureService.class);
		var page = PageRequest.of(0, 100);
		when(erasures.pendingAfter(0L, page)).thenReturn(List.of(
				MemberErasure.request(1, cutoff.plusSeconds(1)),
				MemberErasure.request(2, cutoff),
				MemberErasure.request(3, cutoff.minusSeconds(1))));
		when(erasures.pendingAfter(3L, page)).thenReturn(List.of());
		when(service.purge(3L)).thenReturn(true);
		var logger = (Logger)LoggerFactory.getLogger(MemberErasureJob.class);
		var appender = new ListAppender<ILoggingEvent>();
		appender.start();
		logger.addAppender(appender);
		try {
			new MemberErasureJob(Clock.fixed(now, ZoneOffset.UTC), erasures, service).purge();
			var errors = appender.list.stream()
					.filter(event -> event.getLevel() == Level.ERROR)
					.map(ILoggingEvent::getFormattedMessage)
					.toList();
			assertEquals(List.of("Member erasure overdue: memberId=2, requestedAt=" + cutoff), errors);
			verify(service).purge(1L);
			verify(service).purge(2L);
			verify(service).purge(3L);
		} finally {
			logger.detachAppender(appender);
			appender.stop();
		}
	}
}
