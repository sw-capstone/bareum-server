package com.bareum.server.domain.analysis.dispatch;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.bareum.server.domain.analysis.repository.AnalysisDispatchRepository;
import com.bareum.server.domain.analysis.repository.ReportAnalysisStepRepository;

@DirtiesContext
@SpringBootTest(properties = {
	"analysis.dispatch.enabled=true", "analysis.dispatch.base-url=http://nginx:8081",
	"analysis.dispatch.token=test-token", "analysis.dispatch.poll-delay=50ms",
	"analysis.report-generation.poll-delay=50ms"
})
class AnalysisDispatchSchedulingTests {
	@MockitoBean
	private AnalysisDispatchRepository analysisDispatchRepository;
	@MockitoBean
	private ReportAnalysisStepRepository reportAnalysisStepRepository;

	@Test
	void schedulesReportGenerationWhileTheDispatchThreadIsBusy() throws Exception {
		var dispatchThread = new CompletableFuture<String>();
		var releaseDispatch = new CountDownLatch(1);
		when(analysisDispatchRepository.claim(any(), any())).thenAnswer(inv -> {
			dispatchThread.complete(Thread.currentThread().getName());
			releaseDispatch.await();
			return Optional.empty();
		});
		try {
			assertTrue(dispatchThread.get(5, TimeUnit.SECONDS).startsWith("analysis-dispatch-"));
			var reportThread = new CompletableFuture<String>();
			when(reportAnalysisStepRepository.findNextReportGeneration()).thenAnswer(inv -> {
				reportThread.complete(Thread.currentThread().getName());
				return Optional.empty();
			});
			assertTrue(reportThread.get(5, TimeUnit.SECONDS).startsWith("analysis-report-generation-"));
		} finally {
			releaseDispatch.countDown();
		}
	}
}
