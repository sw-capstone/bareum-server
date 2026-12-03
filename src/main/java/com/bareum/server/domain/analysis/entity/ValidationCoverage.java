package com.bareum.server.domain.analysis.entity;

import com.bareum.server.domain.analysis.exception.AnalysisErrorCode;
import com.bareum.server.domain.analysis.exception.AnalysisException;
import com.fasterxml.jackson.annotation.JsonCreator;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import tools.jackson.databind.JsonNode;

@Embeddable
public record ValidationCoverage(
	@Column(name = "total_checks") Integer totalChecks,
	@Column(name = "evaluated_checks") Integer evaluatedChecks,
	@Column(name = "undetermined_checks") Integer undeterminedChecks
) {
	@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
	public static ValidationCoverage fromJson(JsonNode node) {
		int total = count(node, "totalChecks");
		int evaluated = count(node, "evaluatedChecks");
		int undetermined = count(node, "undeterminedChecks");
		if (evaluated > total - undetermined) {
			throw new AnalysisException(AnalysisErrorCode.INVALID_FINISHED_SNAPSHOT);
		}
		return new ValidationCoverage(total, evaluated, undetermined);
	}

	private static int count(JsonNode node, String field) {
		var value = node.path(field);
		if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 0) {
			throw new AnalysisException(AnalysisErrorCode.INVALID_FINISHED_SNAPSHOT);
		}
		return value.intValue();
	}
}
