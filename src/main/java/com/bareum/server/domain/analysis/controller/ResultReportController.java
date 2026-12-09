package com.bareum.server.domain.analysis.controller;

import org.springframework.web.bind.annotation.RestController;

import com.bareum.server.domain.analysis.dto.response.ResultReportListResponse;
import com.bareum.server.domain.analysis.service.query.AnalysisResultService;
import com.bareum.server.global.security.LoginPrincipal;

import lombok.RequiredArgsConstructor;

@RestController
@RequiredArgsConstructor
public class ResultReportController implements ResultReportControllerDocs {
	private final AnalysisResultService results;

	@Override
	public ResultReportListResponse list(String keyword, int page, LoginPrincipal principal) {
		return results.listReports(principal.memberId(), keyword, page);
	}
}
