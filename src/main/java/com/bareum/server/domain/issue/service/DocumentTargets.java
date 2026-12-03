package com.bareum.server.domain.issue.service;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import com.bareum.server.domain.issue.dto.IssueGroupListResponse.PdfHighlight;
import com.bareum.server.domain.issue.dto.IssueGroupListResponse.SourceLocation;
import com.bareum.server.domain.issue.enums.IssueScope;
import com.bareum.server.domain.report.body.ReportBody;
import com.bareum.server.domain.report.body.ReportBody.Cell;
import com.bareum.server.domain.report.body.ReportBody.SourceRef;
import com.bareum.server.domain.report.body.ReportBody.TableBlock;
import com.bareum.server.domain.report.body.ReportBody.TextBlock;
import com.bareum.server.domain.report.body.ReportBody.Unit;

// 분석 요청에 사용한 본문의 ID로만 위치를 찾는다. 문장 좌표의 정밀도는 원래 블록이나 셀에서 가져온다.
final class DocumentTargets {
	record Target(
		IssueScope scope,
		int order,
		String originalText,
		SourceLocation location,
		List<PdfHighlight> highlights
	) {
	}

	private final Map<UUID, Target> targets = new HashMap<>();

	DocumentTargets(ReportBody body) {
		Map<Integer, String> coordinates = new HashMap<>();
		body.pages().forEach(page -> coordinates.put(page.number(), page.coordinateSystem()));
		for (var block : body.blocks()) {
			var boxes = highlights(block.sourceRefs(), coordinates);
			if (block instanceof TextBlock text) {
				put(IssueScope.PARAGRAPH, block.id(), block.id(), null, null, null, text.text(), boxes);
				addUnits(text.units(), block.id(), null, boxes);
			} else if (block instanceof TableBlock table) {
				for (Cell cell : table.cells()
						.stream()
						.sorted(Comparator.comparingInt(Cell::row)
								.thenComparingInt(Cell::column))
						.toList()) {
					addUnits(cell.units(), block.id(), cell.id(), highlights(cell.sourceRefs(), coordinates));
				}
			}
		}
		for (var section : body.sections()) {
			var heading = targets.get(section.headingBlockId());
			if (heading != null) {
				var location = new SourceLocation(section.id(), section.headingBlockId(), null, null, null);
				targets.put(section.id(),
						new Target(IssueScope.SECTION, heading.order(), heading.originalText(), location,
								heading.highlights()));
			}
		}
	}

	Target find(UUID id) {
		return targets.get(id);
	}

	private void addUnits(List<Unit> units, UUID block, UUID cell, List<PdfHighlight> boxes) {
		for (Unit unit : units) {
			put(IssueScope.SENTENCE, unit.id(), block, cell, unit.start(), unit.end(), unit.text(), boxes);
		}
	}

	private void put(
		IssueScope scope,
		UUID id,
		UUID block,
		UUID cell,
		Integer start,
		Integer end,
		String originalText,
		List<PdfHighlight> boxes
	) {
		targets.put(id, new Target(scope, targets.size(), originalText, new SourceLocation(id, block, cell, start, end),
				boxes));
	}

	private static List<PdfHighlight> highlights(List<SourceRef> refs, Map<Integer, String> coordinates) {
		return refs.stream()
				.map(SourceRef::location)
				.filter(Objects::nonNull)
				.map(loc -> new PdfHighlight(loc.page(), loc.bbox(), loc.precision(), coordinates.get(loc.page())))
				.distinct()
				.toList();
	}
}
