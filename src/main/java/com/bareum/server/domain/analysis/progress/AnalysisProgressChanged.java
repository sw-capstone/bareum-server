package com.bareum.server.domain.analysis.progress;

import com.bareum.server.domain.analysis.entity.ReportAnalysis;

public record AnalysisProgressChanged(
	long analysisId,
	long version
) {
	public AnalysisProgressChanged(ReportAnalysis analysis) {
		this(analysis.getId(), analysis.getProgressVersion());
	}
}
