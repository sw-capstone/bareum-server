package com.bareum.server.domain.report.dto.response;

import java.util.List;

import com.bareum.server.domain.report.body.ReportBody.Warning;
import com.bareum.server.domain.report.entity.ReportParseAttempt;
import com.bareum.server.domain.report.enums.ExtractionQuality;
import com.bareum.server.domain.report.enums.ParseStatus;
import com.bareum.server.domain.report.exception.ReportErrorCode;
import com.bareum.server.domain.report.exception.ReportException;

import io.swagger.v3.oas.annotations.media.Schema;

/** 저장된 보고서와 본문, 파싱 결과를 응답한다. */
public record ReportUploadResponse(
	Long reportId,
	@Schema(description = "접수 시 사용자별 중복을 구분해 확정한 원본 파일명", maxLength = 255) String filename,
	Long contentId,
	Long parseAttemptId,
	@Schema(allowableValues = "SUCCEEDED") ParseStatus parseStatus,
	ExtractionQuality extractionQuality,
	List<Warning> warnings
) {
	public ReportUploadResponse {
		warnings = List.copyOf(warnings);
	}

	public static ReportUploadResponse from(ReportParseAttempt attempt, String filename) {
		if (attempt.getProcessStatus() != ParseStatus.SUCCEEDED) {
			throw new ReportException(ReportErrorCode.INVALID_INTAKE_RESULT);
		}
		return new ReportUploadResponse(attempt.getReport().getId(), filename, attempt.getProducedContent().getId(),
				attempt.getId(), attempt.getProcessStatus(), attempt.getExtractionQuality(),
				attempt.getProducedContent().getContent().warnings());
	}
}
