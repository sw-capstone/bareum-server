package com.bareum.server.domain.report.service.command;

import java.time.Clock;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.bareum.server.domain.analysis.exception.AnalysisErrorCode;
import com.bareum.server.domain.analysis.exception.AnalysisException;
import com.bareum.server.domain.analysis.repository.ReportAnalysisRepository;
import com.bareum.server.domain.member.repository.MemberRepository;
import com.bareum.server.domain.report.exception.ReportErrorCode;
import com.bareum.server.domain.report.exception.ReportException;
import com.bareum.server.domain.report.repository.ReportFileRepository;
import com.bareum.server.domain.report.repository.ReportIntakeRequestRepository;
import com.bareum.server.domain.report.repository.ReportRepository;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class ReportDeletionService {
	private final MemberRepository members;
	private final ReportRepository reports;
	private final ReportIntakeRequestRepository intakes;
	private final ReportAnalysisRepository analyses;
	private final ReportFileRepository files;
	private final Clock clock;

	@Transactional
	public void delete(long memberId, long reportId) {
		// 분석 시작과 재시도가 새 실행을 등록하거나 리포트 생성을 재개하는 동안 삭제하지 않는다.
		members.findByIdForUpdate(memberId).orElseThrow(() -> new ReportException(ReportErrorCode.REPORT_NOT_FOUND));
		// 변환 PDF를 추가하는 접수 작업도 같은 접수 행을 잠근다.
		intakes.lockProcessingUpload(memberId, reportId);
		var report = reports.findOwnedForUpdate(reportId, memberId)
				.orElseThrow(() -> new ReportException(ReportErrorCode.REPORT_NOT_FOUND));
		if (report.getDeletedAt() != null) {
			return;
		}
		if (analyses.hasUnfinishedWorkForReport(reportId)) {
			throw new AnalysisException(AnalysisErrorCode.ANALYSIS_IN_PROGRESS);
		}
		var now = clock.instant();
		report.softDelete(now);
		analyses.softDeleteForReport(reportId, now);
		files.findByReportIdOrderById(reportId).forEach(file -> file.scheduleDeletion(now, now));
	}
}
