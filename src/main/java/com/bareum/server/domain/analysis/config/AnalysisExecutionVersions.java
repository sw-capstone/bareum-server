package com.bareum.server.domain.analysis.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import com.bareum.server.domain.analysis.exception.AnalysisErrorCode;
import com.bareum.server.domain.analysis.exception.AnalysisException;

@ConfigurationProperties("analysis")
public record AnalysisExecutionVersions(
	String rulesetVersion,
	String promptVersion
) {
	public void requireConfigured() {
		if (!valid(rulesetVersion) || !valid(promptVersion)) {
			throw new AnalysisException(AnalysisErrorCode.EXECUTION_VERSIONS_UNAVAILABLE);
		}
	}

	private static boolean valid(String version) {
		return version != null && !version.isBlank() && version.length() <= 255;
	}
}
