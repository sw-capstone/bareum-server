package com.bareum.server.domain.analysis.generation;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods = false)
@Import(AnalysisReportGenerationJob.class)
class AnalysisReportGenerationConfig {
	@Bean(defaultCandidate = false)
	ThreadPoolTaskScheduler analysisReportGenerationScheduler() {
		var scheduler = new ThreadPoolTaskScheduler();
		scheduler.setPoolSize(1);
		scheduler.setThreadNamePrefix("analysis-report-generation-");
		return scheduler;
	}
}
