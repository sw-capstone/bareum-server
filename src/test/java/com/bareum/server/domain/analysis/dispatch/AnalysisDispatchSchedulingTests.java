package com.bareum.server.domain.analysis.dispatch;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.bareum.server.domain.analysis.repository.AnalysisDispatchRepository;

@DirtiesContext
@SpringBootTest(properties = {
	"analysis.dispatch.enabled=true", "analysis.dispatch.base-url=http://nginx:8081",
	"analysis.dispatch.token=test-token", "analysis.dispatch.poll-delay=50ms"
})
class AnalysisDispatchSchedulingTests {
	@MockitoBean
	private AnalysisDispatchRepository jobs;

	@Test
	void claimsDueJobsOnTheDedicatedThreadWhenEnabled() throws Exception {
		var thread = new CompletableFuture<String>();
		when(jobs.claim(any(), any())).thenAnswer(inv -> {
			thread.complete(Thread.currentThread().getName());
			return Optional.empty();
		});
		assertTrue(thread.get(5, TimeUnit.SECONDS).startsWith("analysis-dispatch-"));
	}
}
