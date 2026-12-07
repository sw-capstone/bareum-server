package com.bareum.server.domain.analysis.controller;

import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.DeferredResult;

import com.bareum.server.domain.analysis.dto.request.AnalysisStartRequest;
import com.bareum.server.domain.analysis.dto.response.AnalysisReportResponse;
import com.bareum.server.domain.analysis.dto.response.AnalysisResultResponse;
import com.bareum.server.domain.analysis.dto.response.AnalysisStartResponse;
import com.bareum.server.domain.analysis.dto.response.AnalysisStatusResponse;
import com.bareum.server.domain.analysis.service.command.AnalysisRecordCommandService;
import com.bareum.server.domain.analysis.service.command.AnalysisStartService;
import com.bareum.server.domain.analysis.service.query.AnalysisResultService;
import com.bareum.server.domain.analysis.service.query.AnalysisStatusService;
import com.bareum.server.global.security.LoginPrincipal;

import lombok.RequiredArgsConstructor;

@RestController
@RequiredArgsConstructor
public class AnalysisController implements AnalysisControllerDocs {
	private final AnalysisStartService starts;
	private final AnalysisRecordCommandService records;
	private final AnalysisStatusService statuses;
	private final AnalysisResultService results;

	@Override
	public AnalysisReportResponse report(long analysisId, LoginPrincipal principal) {
		return results.getReport(principal.memberId(), analysisId);
	}

	@Override
	public AnalysisResultResponse result(long analysisId, LoginPrincipal principal) {
		return results.get(principal.memberId(), analysisId);
	}

	@Override
	public ResponseEntity<AnalysisStartResponse> start(
		AnalysisStartRequest request,
		UUID requestKey,
		LoginPrincipal principal
	) {
		long id = starts.start(principal.memberId(), request.reportId(), requestKey);
		return ResponseEntity.accepted().body(new AnalysisStartResponse(id));
	}

	@Override
	public ResponseEntity<Void> cancel(long analysisId, LoginPrincipal principal) {
		records.cancel(principal.memberId(), analysisId);
		return ResponseEntity.noContent().build();
	}

	@Override
	public ResponseEntity<AnalysisStartResponse> retry(long analysisId, String requestKey, LoginPrincipal principal) {
		long resultId = starts.retry(principal.memberId(), analysisId, UUID.fromString(requestKey));
		return ResponseEntity.accepted().body(new AnalysisStartResponse(resultId));
	}

	@Override
	public DeferredResult<ResponseEntity<AnalysisStatusResponse>>
			status(long analysisId, Long afterVersion, LoginPrincipal principal) {
		return statuses.get(principal.memberId(), analysisId, afterVersion);
	}
}
