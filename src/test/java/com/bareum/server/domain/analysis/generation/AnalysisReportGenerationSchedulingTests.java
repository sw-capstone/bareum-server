package com.bareum.server.domain.analysis.generation;

import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.bareum.server.domain.analysis.repository.ReportAnalysisStepRepository;

@DirtiesContext
@SpringBootTest(properties = {
	"analysis.dispatch.enabled=false", "analysis.dispatch.poll-delay=1d", "analysis.report-generation.poll-delay=50ms"
})
class AnalysisReportGenerationSchedulingTests {
	@MockitoBean
	private ReportAnalysisStepRepository reportAnalysisStepRepository;

	@Test
	void pollsForReportsAtItsOwnIntervalWithDispatchDisabled() {
		verify(reportAnalysisStepRepository, timeout(5000).atLeast(2)).findNextReportGeneration();
	}
}
