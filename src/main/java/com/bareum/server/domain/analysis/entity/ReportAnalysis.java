package com.bareum.server.domain.analysis.entity;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import com.bareum.server.domain.analysis.enums.AnalysisStatus;
import com.bareum.server.domain.analysis.exception.AnalysisErrorCode;
import com.bareum.server.domain.analysis.exception.AnalysisException;
import com.bareum.server.domain.report.entity.ReportContent;
import com.bareum.server.global.entity.BaseTimeEntity;

import jakarta.persistence.Column;
import jakarta.persistence.Embedded;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import tools.jackson.databind.JsonNode;

/** 고정된 보고서 본문을 기준으로 분석 요청과 처리 상태를 저장한다. */
@Entity
@Table(name = "report_analysis")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ReportAnalysis extends BaseTimeEntity {

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	@Column(name = "id", nullable = false)
	private Long id;

	@ManyToOne(fetch = FetchType.LAZY, optional = false)
	@JoinColumn(name = "content_id", nullable = false)
	private ReportContent content;

	@Column(name = "request_key", nullable = false, unique = true)
	private UUID requestKey;

	@Column(name = "total_score", nullable = true, precision = 5, scale = 2)
	private BigDecimal totalScore;

	@Column(name = "ai_finished_at")
	private Instant aiFinishedAt;

	@JdbcTypeCode(SqlTypes.JSON)
	@Column(name = "ai_issue_groups", columnDefinition = "jsonb")
	private JsonNode aiIssueGroups;

	@Embedded
	private ValidationCoverage validationCoverage;

	@Enumerated(EnumType.STRING)
	@Column(name = "status", nullable = false, length = 30)
	private AnalysisStatus status;

	@Column(name = "progress_version", nullable = false)
	private long progressVersion;

	@Column(name = "started_at", nullable = true)
	private Instant startedAt;

	@Column(name = "finished_at", nullable = true)
	private Instant finishedAt;

	@Column(name = "deleted_at")
	private Instant deletedAt;

	@Column(name = "failure_code", nullable = true, length = 30)
	private String failureCode;

	@Column(name = "failure_reason", nullable = true, columnDefinition = "text")
	private String failureReason;

	@Column(name = "ruleset_version", nullable = false, length = 255)
	private String rulesetVersion;

	@Column(name = "prompt_version", nullable = false, length = 255)
	private String promptVersion;

	private ReportAnalysis(ReportContent content, UUID requestKey, String rulesetVersion, String promptVersion) {
		Objects.requireNonNull(content, "content");
		Objects.requireNonNull(requestKey, "requestKey");
		content.getReport().requireActiveIntake();
		this.content = content;
		this.requestKey = requestKey;
		this.status = AnalysisStatus.PENDING;
		this.rulesetVersion = rulesetVersion;
		this.promptVersion = promptVersion;
	}

	public static ReportAnalysis request(
		ReportContent content,
		UUID requestKey,
		String rulesetVersion,
		String promptVersion
	) {
		return new ReportAnalysis(content, requestKey, rulesetVersion, promptVersion);
	}

	public void start(Instant startedAt) {
		if (status != AnalysisStatus.PENDING) {
			throw new AnalysisException(AnalysisErrorCode.ANALYSIS_NOT_PENDING);
		}
		this.startedAt = Objects.requireNonNull(startedAt, "startedAt");
		status = AnalysisStatus.PROCESSING;
		progressVersion++;
	}

	public void recordStepProgress(Instant firstObservedAt) {
		if (status == AnalysisStatus.PENDING) {
			start(firstObservedAt);
		} else {
			requireProcessing();
			progressVersion++;
		}
	}

	public void recordScore(BigDecimal totalScore) {
		requireProcessing();
		if (!isStorableScore(totalScore)) {
			throw new AnalysisException(AnalysisErrorCode.INVALID_SCORE);
		}
		if (this.totalScore == null) {
			this.totalScore = totalScore;
		} else if (this.totalScore.compareTo(totalScore) != 0) {
			throw new AnalysisException(AnalysisErrorCode.INVALID_SCORE);
		}
	}

	public static boolean isStorableScore(BigDecimal score) {
		return score != null && score.signum() >= 0 && score.precision() - score.scale() <= 3
				&& score.stripTrailingZeros().scale() <= 2;
	}

	public void recordAiCompletion(Instant finishedAt, JsonNode issueGroups, ValidationCoverage validationCoverage) {
		requireProcessing();
		aiFinishedAt = Objects.requireNonNull(finishedAt);
		aiIssueGroups = issueGroups == null ? null : issueGroups.deepCopy();
		this.validationCoverage = validationCoverage;
	}

	public boolean isVisible() {
		var report = content.getReport();
		return deletedAt == null && report.getDeletedAt() == null && report.getIntakeCancelledAt() == null;
	}

	// 대기 중이거나 취소된 분석은 결과 집계와 이슈 카드를 조회할 수 없다.
	public boolean hasQueryableResult() {
		return status != AnalysisStatus.PENDING && status != AnalysisStatus.CANCELLED;
	}

	public boolean isAwaitingAiResult() {
		return aiFinishedAt == null && (status == AnalysisStatus.PENDING || status == AnalysisStatus.PROCESSING);
	}

	public void advanceProgressVersion() {
		progressVersion++;
	}

	void reopenReportGeneration() {
		if (status != AnalysisStatus.REPORT_GENERATION_FAILED || totalScore == null || aiFinishedAt == null
				|| aiIssueGroups == null) {
			throw new AnalysisException(AnalysisErrorCode.ANALYSIS_RETRY_UNAVAILABLE);
		}
		status = AnalysisStatus.PROCESSING;
		finishedAt = null;
		failureCode = null;
		failureReason = null;
		advanceProgressVersion();
	}

	void requireScoreForReportGeneration() {
		requireProcessing();
		if (totalScore == null) {
			throw new AnalysisException(AnalysisErrorCode.SCORE_NOT_RECORDED);
		}
	}

	void finishReportGenerationSucceeded(Instant finishedAt) {
		requireScoreForReportGeneration();
		validateFinishTime(finishedAt);
		this.finishedAt = finishedAt;
		status = AnalysisStatus.SUCCEEDED;
	}

	void finishReportGenerationFailed(String failureCode, String failureReason, Instant finishedAt) {
		requireScoreForReportGeneration();
		finishFailure(AnalysisStatus.REPORT_GENERATION_FAILED, failureCode, failureReason, finishedAt);
	}

	public void fail(String failureCode, String failureReason, Instant finishedAt) {
		finishFailure(AnalysisStatus.FAILED, failureCode, failureReason, finishedAt);
	}

	public void finishPartiallyFailed(String failureCode, String failureReason, Instant finishedAt) {
		finishFailure(AnalysisStatus.PARTIAL_FAILED, failureCode, failureReason, finishedAt);
	}

	private void finishFailure(AnalysisStatus result, String failureCode, String failureReason, Instant finishedAt) {
		requireProcessing();
		validateFinishTime(finishedAt);
		this.failureCode = failureCode;
		this.failureReason = failureReason;
		this.finishedAt = finishedAt;
		status = result;
	}

	public void cancel(Instant finishedAt) {
		if (status != AnalysisStatus.PENDING && status != AnalysisStatus.PROCESSING) {
			throw new AnalysisException(AnalysisErrorCode.ANALYSIS_ALREADY_FINISHED);
		}
		validateFinishTime(finishedAt);
		this.finishedAt = finishedAt;
		totalScore = null;
		aiIssueGroups = null;
		validationCoverage = null;
		status = AnalysisStatus.CANCELLED;
	}

	public void softDelete(Instant deletedAt) {
		if (status == AnalysisStatus.PENDING || status == AnalysisStatus.PROCESSING) {
			throw new AnalysisException(AnalysisErrorCode.ANALYSIS_IN_PROGRESS);
		}
		Objects.requireNonNull(deletedAt, "deletedAt");
		if (this.deletedAt == null) {
			this.deletedAt = deletedAt;
		}
	}

	private void requireProcessing() {
		if (status != AnalysisStatus.PROCESSING) {
			throw new AnalysisException(AnalysisErrorCode.ANALYSIS_NOT_PROCESSING);
		}
	}

	private void validateFinishTime(Instant finishedAt) {
		Objects.requireNonNull(finishedAt, "finishedAt");
		if (startedAt != null && finishedAt.isBefore(startedAt)) {
			throw new AnalysisException(AnalysisErrorCode.INVALID_EXECUTION_TIME);
		}
	}
}
