package com.bareum.server.domain.analysis.dispatch;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import com.bareum.server.domain.analysis.repository.AnalysisDispatchRepository;
import com.bareum.server.domain.analysis.service.command.AnalysisStatusRecoveryService;

import tools.jackson.databind.json.JsonMapper;

/** AI 분석 전송 워커와 전용 스케줄러를 구성한다. */
// TODO(#80) AI 연동이 완료되면 analysis.dispatch.enabled 설정과 활성화 조건을 제거한다.
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "analysis.dispatch.enabled", havingValue = "true")
class AnalysisDispatchConfig {
	@Bean(defaultCandidate = false)
	ThreadPoolTaskScheduler analysisDispatchScheduler() {
		var scheduler = new ThreadPoolTaskScheduler();
		scheduler.setPoolSize(1);
		scheduler.setThreadNamePrefix("analysis-dispatch-");
		return scheduler;
	}

	@Bean(defaultCandidate = false)
	HttpClient analysisDispatchHttpClient() {
		return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
	}

	@Bean
	AnalysisDispatchWorker analysisDispatchWorker(
		AnalysisDispatchRepository jobs,
		AnalysisStatusRecoveryService recovery,
		Clock clock,
		JsonMapper mapper,
		@Qualifier("analysisDispatchHttpClient") HttpClient http,
		@Value("${analysis.dispatch.base-url}") URI baseUrl,
		@Value("${analysis.dispatch.token}") String token,
		@Value("${analysis.dispatch.timeout:10s}") Duration timeout,
		@Value("${analysis.dispatch.progress-check-delay}") Duration progressCheckDelay
	) {
		boolean internalProxy = "http".equalsIgnoreCase(baseUrl.getScheme())
				&& "nginx".equalsIgnoreCase(baseUrl.getHost()) && baseUrl.getPort() == 8081;
		if (baseUrl.getHost() == null || !(internalProxy || "https".equalsIgnoreCase(baseUrl.getScheme()))
				|| baseUrl.getUserInfo() != null || baseUrl.getQuery() != null || baseUrl.getFragment() != null
				|| !("/".equals(baseUrl.getPath()) || baseUrl.getPath().isEmpty())) {
			throw new IllegalArgumentException("분석 AI 서버의 기본 주소로 http://nginx:8081 또는 HTTPS 기본 주소를 지정해야 합니다.");
		}
		var ai = new AnalysisAiClient(http, mapper, baseUrl, token, timeout, clock);
		// 한 번 선점한 작업이 상태 조회 후 같은 입력을 다시 전송할 수 있다.
		return new AnalysisDispatchWorker(jobs, ai, recovery, clock, timeout.multipliedBy(3).plusSeconds(5),
				progressCheckDelay);
	}
}
