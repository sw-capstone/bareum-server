package com.bareum.server.domain.issue.snapshot;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.List;

import com.bareum.server.domain.analysis.enums.AnalysisAreaCode;
import com.bareum.server.domain.analysis.exception.AnalysisErrorCode;
import com.bareum.server.domain.analysis.exception.AnalysisException;
import com.bareum.server.domain.issue.enums.EvidenceType;
import com.bareum.server.domain.issue.enums.IssueScope;
import com.bareum.server.domain.issue.enums.IssueSeverity;
import com.bareum.server.domain.issue.enums.SuggestionGenerationType;

import tools.jackson.databind.JsonNode;

public record IssueCardDetailsV1(
	List<Finding> issues,
	Suggestion suggestion
) {
	public record Finding(
		AnalysisAreaCode areaCode,
		IssueSeverity severity,
		String title,
		String reason,
		String reviewGuidance,
		List<Evidence> evidences
	) {
	}
	public record Evidence(
		EvidenceType type,
		String title,
		String locator,
		String quote,
		String url
	) {
	}
	public record Suggestion(
		SuggestionGenerationType type,
		JsonNode changes
	) {
	}

	public static IssueCardDetailsV1 read(IssueScope scope, Iterable<JsonNode> fragments) {
		var findings = new ArrayList<Finding>();
		Suggestion suggestion = null;
		for (var fragment : fragments) {
			var issues = fragment.path("issues");
			if (!issues.isArray() || issues.isEmpty() || !fragment.has("suggestion")) {
				throw invalid();
			}
			for (var input : issues) {
				findings.add(readFinding(input));
			}
			var proposed = fragment.get("suggestion");
			if (!proposed.isNull()) {
				var next = readSuggestion(scope, proposed);
				if (suggestion != null && !suggestion.equals(next)) {
					throw invalid();
				}
				suggestion = next;
			}
		}
		return new IssueCardDetailsV1(List.copyOf(findings), suggestion);
	}

	private static Finding readFinding(JsonNode input) {
		var area = enumValue(AnalysisAreaCode.class, input.path("areaCode"));
		var severity = enumValue(IssueSeverity.class, input.path("severity"));
		var guidance = input.path("reviewGuidance");
		String reviewGuidance = guidance.isNull() && severity != IssueSeverity.UNDETERMINED ? null : text(guidance);
		var evidences = input.path("evidences");
		if (!evidences.isArray()) {
			throw invalid();
		}
		return new Finding(area, severity, bounded(text(input.path("title"))), text(input.path("reason")),
				reviewGuidance, evidences.values().stream().map(IssueCardDetailsV1::readEvidence).toList());
	}

	private static Evidence readEvidence(JsonNode input) {
		var location = input.path("sourceLocator");
		String locator = null;
		if (!location.isNull() && !location.isMissingNode()) {
			if (!location.isString()) {
				throw invalid();
			}
			locator = bounded(location.asString());
		}
		var link = input.path("sourceUrl");
		String url = link.isNull() ? null : absoluteUri(text(link));
		return new Evidence(enumValue(EvidenceType.class, input.path("evidenceType")),
				bounded(text(input.path("sourceTitle"))), locator, text(input.path("quotedText")), url);
	}

	private static Suggestion readSuggestion(IssueScope scope, JsonNode input) {
		var changes = input.path("changes");
		if (scope != IssueScope.SENTENCE || !changes.isArray() || changes.size() != 1) {
			throw invalid();
		}
		text(changes.get(0).path("replacement"));
		return new Suggestion(enumValue(SuggestionGenerationType.class, input.path("generationType")), changes);
	}

	private static String text(JsonNode value) {
		if (!value.isString() || value.asString().isBlank()) {
			throw invalid();
		}
		return value.asString();
	}

	private static String bounded(String value) {
		if (value.codePointCount(0, value.length()) > 255) {
			throw invalid();
		}
		return value;
	}

	private static <E extends Enum<E>> E enumValue(Class<E> type, JsonNode value) {
		try {
			return Enum.valueOf(type, text(value));
		} catch (IllegalArgumentException ex) {
			throw invalid();
		}
	}

	private static String absoluteUri(String value) {
		try {
			if (new URI(value).isAbsolute()) {
				return value;
			}
		} catch (URISyntaxException ex) {
			throw invalid();
		}
		throw invalid();
	}

	private static AnalysisException invalid() {
		return new AnalysisException(AnalysisErrorCode.INVALID_FINISHED_SNAPSHOT);
	}
}
