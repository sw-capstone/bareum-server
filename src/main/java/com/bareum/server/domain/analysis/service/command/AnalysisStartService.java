package com.bareum.server.domain.analysis.service.command;

import java.time.Clock;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.postgresql.util.PSQLException;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.bareum.server.domain.analysis.config.AnalysisExecutionVersions;
import com.bareum.server.domain.analysis.entity.ReportAnalysis;
import com.bareum.server.domain.analysis.entity.ReportAnalysisStep;
import com.bareum.server.domain.analysis.enums.AnalysisStepCode;
import com.bareum.server.domain.analysis.exception.AnalysisErrorCode;
import com.bareum.server.domain.analysis.exception.AnalysisException;
import com.bareum.server.domain.analysis.progress.AnalysisProgressChanged;
import com.bareum.server.domain.analysis.repository.AnalysisDispatchRepository;
import com.bareum.server.domain.analysis.repository.ReportAnalysisRepository;
import com.bareum.server.domain.analysis.repository.ReportAnalysisStepRepository;
import com.bareum.server.domain.auth.exception.AuthErrorCode;
import com.bareum.server.domain.auth.exception.AuthException;
import com.bareum.server.domain.member.enums.MemberStatus;
import com.bareum.server.domain.member.repository.MemberRepository;
import com.bareum.server.domain.report.entity.ReportContent;
import com.bareum.server.domain.report.exception.ReportErrorCode;
import com.bareum.server.domain.report.exception.ReportException;
import com.bareum.server.domain.report.repository.ReportParseAttemptRepository;
import com.bareum.server.domain.report.repository.ReportRepository;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
@EnableConfigurationProperties(AnalysisExecutionVersions.class)
public class AnalysisStartService {
	private final MemberRepository memberRepository;
	private final ReportRepository reportRepository;
	private final ReportParseAttemptRepository reportParseAttemptRepository;
	private final ReportAnalysisRepository reportAnalysisRepository;
	private final ReportAnalysisStepRepository reportAnalysisStepRepository;
	private final AnalysisDispatchRepository analysisDispatchRepository;
	private final AnalysisExecutionVersions analysisExecutionVersions;
	private final Clock clock;
	private final ApplicationEventPublisher events;

	@Transactional
	public long start(long memberId, long reportId, UUID requestKey) {
		// 사용자 잠금은 서로 다른 보고서의 동시 시작을, 보고서 잠금은 접수 취소와의 경합을 막는다.
		lockActiveMember(memberId);
		var report = reportRepository.findOwnedForUpdate(reportId, memberId)
				.orElseThrow(() -> new ReportException(ReportErrorCode.REPORT_NOT_FOUND));
		report.requireActiveIntake();

		var previous = replay(requestKey, reportId, null);
		if (previous.isPresent()) {
			return previous.get();
		}
		requireNoActiveAnalysis(memberId);
		var content = readyContent(memberId, reportId);
		requireNoSuccessfulAnalysis(content);
		long id = enqueueAnalysis(content, requestKey);
		recordRequest(requestKey, null, id);
		return id;
	}

	@Transactional
	public long retry(long memberId, long analysisId, UUID requestKey) {
		lockActiveMember(memberId);
		var source = reportAnalysisRepository.findOwnedForUpdate(memberId, analysisId)
				.filter(ReportAnalysis::isVisible)
				.orElseThrow(() -> new AnalysisException(AnalysisErrorCode.ANALYSIS_NOT_FOUND));
		var content = source.getContent();
		long reportId = content.getReport().getId();
		var previous = replay(requestKey, reportId, analysisId);
		if (previous.isPresent()) {
			return previous.get();
		}
		requireNoActiveAnalysis(memberId);
		requireNoSuccessfulAnalysis(content);
		long resultId = switch (source.getStatus()) {
			case FAILED, PARTIAL_FAILED -> enqueueAnalysis(content, requestKey);
			case REPORT_GENERATION_FAILED -> {
				var step = reportAnalysisStepRepository
						.findActiveReportStep(analysisId, AnalysisStepCode.REPORT_GENERATION)
						.orElseThrow(() -> new AnalysisException(AnalysisErrorCode.ANALYSIS_STEPS_INCOMPLETE));
				step.reopenReportGeneration(requestKey, clock.instant());
				events.publishEvent(new AnalysisProgressChanged(source));
				yield analysisId;
			}
			default -> throw new AnalysisException(AnalysisErrorCode.ANALYSIS_RETRY_UNAVAILABLE);
		};
		recordRequest(requestKey, analysisId, resultId);
		return resultId;
	}

	private void lockActiveMember(long memberId) {
		memberRepository.findByIdForUpdate(memberId)
				.filter(member -> member.getStatus() == MemberStatus.ACTIVE && member.getWithdrawnAt() == null)
				.orElseThrow(() -> new AuthException(AuthErrorCode.INVALID_ACCESS_TOKEN));
	}

	private Optional<Long> replay(UUID key, long reportId, Long sourceId) {
		return reportAnalysisRepository.findPreviousRequest(key).map(request -> {
			if (request.getReportId() != reportId || request.getDeletedAt() != null
					|| !Objects.equals(request.getRetrySourceId(), sourceId)) {
				throw new AnalysisException(AnalysisErrorCode.REQUEST_KEY_CONFLICT);
			}
			return request.getAnalysisId();
		});
	}

	private void recordRequest(UUID key, Long sourceId, long resultId) {
		if (reportAnalysisRepository.recordRequest(key, sourceId, resultId) == 0) {
			throw new AnalysisException(AnalysisErrorCode.REQUEST_KEY_CONFLICT);
		}
	}

	private void requireNoActiveAnalysis(long memberId) {
		if (reportAnalysisRepository.hasActiveAnalysis(memberId)) {
			throw new AnalysisException(AnalysisErrorCode.ACTIVE_ANALYSIS_EXISTS);
		}
	}

	private ReportContent readyContent(long memberId, long reportId) {
		var target = reportRepository.findOwnedPreview(reportId, memberId)
				.filter(pdf -> pdf.getContentId() != null && pdf.getObjectKey() != null)
				.orElseThrow(() -> new AnalysisException(AnalysisErrorCode.INPUT_NOT_READY));
		return reportParseAttemptRepository.findSuccessfullyParsedContent(target.getContentId())
				.orElseThrow(() -> new AnalysisException(AnalysisErrorCode.INPUT_NOT_READY));
	}

	private void requireNoSuccessfulAnalysis(ReportContent content) {
		if (reportAnalysisRepository.hasVisibleSuccess(content.getId())) {
			throw new AnalysisException(AnalysisErrorCode.SUCCESSFUL_ANALYSIS_EXISTS);
		}
	}

	private long enqueueAnalysis(ReportContent content, UUID requestKey) {
		analysisExecutionVersions.requireConfigured();
		var analysis = register(content, requestKey);
		for (var code : AnalysisStepCode.values()) {
			reportAnalysisStepRepository.save(ReportAnalysisStep.create(code, analysis));
		}
		analysisDispatchRepository.enqueue(analysis.getId());
		return analysis.getId();
	}

	private ReportAnalysis register(ReportContent content, UUID requestKey) {
		try {
			return reportAnalysisRepository.save(ReportAnalysis.request(content, requestKey,
					analysisExecutionVersions.rulesetVersion(), analysisExecutionVersions.promptVersion()));
		} catch (DataIntegrityViolationException failure) {
			// 서로 다른 사용자 트랜잭션이 같은 UUID를 동시에 등록한 경우에도 같은 충돌을 반환한다.
			if (failure.getMostSpecificCause() instanceof PSQLException sql
					&& sql.getServerErrorMessage() != null
					&& "report_analysis_request_key_key".equals(sql.getServerErrorMessage().getConstraint())) {
				throw new AnalysisException(AnalysisErrorCode.REQUEST_KEY_CONFLICT);
			}
			throw failure;
		}
	}
}
