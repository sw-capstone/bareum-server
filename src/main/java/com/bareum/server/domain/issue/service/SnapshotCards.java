package com.bareum.server.domain.issue.service;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import com.bareum.server.domain.analysis.enums.AnalysisAreaCode;
import com.bareum.server.domain.issue.dto.IssueGroupListResponse.Card;
import com.bareum.server.domain.issue.enums.IssueScope;
import com.bareum.server.domain.issue.enums.IssueSeverity;
import com.bareum.server.domain.report.body.ReportBody;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import tools.jackson.databind.JsonNode;

@NoArgsConstructor(access = AccessLevel.PRIVATE)
final class SnapshotCards {
	record Draft(
		int index,
		List<JsonNode> fragments,
		IssueScope scope,
		DocumentTargets.Target target,
		Set<String> summaries,
		EnumSet<IssueSeverity> severities,
		EnumSet<AnalysisAreaCode> areas
	) {
		int order() {
			return target == null ? -1 : target.order();
		}

		Card response(long id) {
			return new Card(id, String.join(" ", summaries), scope, severities.iterator().next(), severities, areas,
					target == null ? null : target.location(), target == null ? List.of() : target.highlights());
		}
	}

	static List<Draft> read(
		JsonNode groups,
		Supplier<ReportBody> body,
		Set<AnalysisAreaCode> completed,
		Supplier<? extends RuntimeException> invalid
	) {
		List<Draft> cards = new ArrayList<>();
		Map<UUID, Draft> sentences = new HashMap<>();
		DocumentTargets positions = null;
		for (int i = 0; i < groups.size(); i++) {
			var group = groups.get(i);
			var scope = enumValue(IssueScope.class, group.path("scope"), invalid);
			var id = group.path("targetId");
			DocumentTargets.Target target = null;
			if (scope == IssueScope.DOCUMENT) {
				if (!id.isNull() && !id.isMissingNode()) {
					throw invalid.get();
				}
			} else {
				if (positions == null) {
					positions = new DocumentTargets(body.get());
				}
				UUID targetId;
				try {
					targetId = UUID.fromString(id.asString(""));
				} catch (IllegalArgumentException ex) {
					throw invalid.get();
				}
				target = positions.find(targetId);
				if (target == null || target.scope() != scope || !targetId.toString().equalsIgnoreCase(id.asString())) {
					throw invalid.get();
				}
			}
			var card = scope == IssueScope.SENTENCE ? sentences.get(target.location().targetId()) : null;
			if (card == null) {
				card = new Draft(i, new ArrayList<>(), scope, target, new LinkedHashSet<>(),
						EnumSet.noneOf(IssueSeverity.class),
						EnumSet.noneOf(AnalysisAreaCode.class));
				cards.add(card);
				if (scope == IssueScope.SENTENCE) {
					sentences.put(target.location().targetId(), card);
				}
			}
			card.fragments().add(group);
			addIssues(card, group, completed, invalid);
		}
		return cards;
	}

	private static void addIssues(
		Draft card,
		JsonNode group,
		Set<AnalysisAreaCode> completed,
		Supplier<? extends RuntimeException> invalid
	) {
		var issues = group.path("issues");
		var summary = group.path("summary");
		if (!issues.isArray() || issues.isEmpty() || !summary.isString() || summary.asString().isBlank()) {
			throw invalid.get();
		}
		for (var issue : issues) {
			var area = enumValue(AnalysisAreaCode.class, issue.path("areaCode"), invalid);
			var severity = enumValue(IssueSeverity.class, issue.path("severity"), invalid);
			if (completed.contains(area)) {
				card.areas().add(area);
				card.severities().add(severity);
				card.summaries().add(summary.asString());
			}
		}
	}

	private static <E extends Enum<E>> E enumValue(
		Class<E> type,
		JsonNode value,
		Supplier<? extends RuntimeException> invalid
	) {
		try {
			return Enum.valueOf(type, value.asString(""));
		} catch (IllegalArgumentException ex) {
			throw invalid.get();
		}
	}
}
