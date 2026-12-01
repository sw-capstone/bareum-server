package com.bareum.server.domain.analysis.config;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

import com.bareum.server.domain.auth.exception.AuthErrorCode;
import com.bareum.server.global.security.handler.SecurityProblemWriter;

import jakarta.servlet.http.HttpServletRequest;

/** AI 서버가 Spring에 분석 진행 상황을 보낼 때, 콜백 전용 토큰(ANALYSIS_AI_CALLBACK_TOKEN)을 확인하는 보안 설정 */
@Configuration(proxyBeanMethods = false)
public class AnalysisCallbackSecurityConfig {
	@Bean
	@Order(1) // 콜백 체인 먼저 확인하도록
	SecurityFilterChain analysisCallbackSecurityFilterChain(
		HttpSecurity http,
		SecurityProblemWriter problems,
		@Value("${analysis.callback.token:}") String token
	) throws Exception {
		String path = "/internal/v1/analyses/*/events";
		return http.securityMatcher(path)
				.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
				.csrf(csrf -> csrf.disable())
				.requestCache(cache -> cache.disable())
				.exceptionHandling(errors -> errors.authenticationEntryPoint(
						(request, response, exception) -> problems.write(request, response,
								AuthErrorCode.INVALID_ACCESS_TOKEN)))
				.authorizeHttpRequests(auth -> auth.requestMatchers(HttpMethod.POST, path)
						.access((authentication, context) -> new AuthorizationDecision(
								matchesToken(context.getRequest(), token)))
						.anyRequest()
						.denyAll())
				.build();
	}

	private boolean matchesToken(HttpServletRequest request, String token) {
		var headers = Collections.list(request.getHeaders("Authorization"));
		if (token.isBlank() || headers.size() != 1) {
			return false;
		}
		String value = headers.getFirst();
		return value.regionMatches(true, 0, "Bearer ", 0, 7)
				&& MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8),
						value.substring(7).getBytes(StandardCharsets.UTF_8));
	}
}
