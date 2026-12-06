package com.bareum.server.domain.analysis.exception;

import org.slf4j.event.Level;
import org.springframework.http.HttpStatus;

import com.bareum.server.global.exception.code.BaseErrorCode;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public enum AnalysisErrorCode implements BaseErrorCode {
	INPUT_NOT_FROZEN(HttpStatus.CONFLICT, "ANALYSIS-0001", "분석 기준으로 고정된 본문만 분석할 수 있습니다."),
	ANALYSIS_NOT_PENDING(HttpStatus.CONFLICT, "ANALYSIS-0002", "대기 중인 분석만 시작할 수 있습니다."),
	ANALYSIS_NOT_PROCESSING(HttpStatus.CONFLICT, "ANALYSIS-0003", "진행 중인 분석만 결과를 반영할 수 있습니다."),
	ANALYSIS_ALREADY_FINISHED(HttpStatus.CONFLICT, "ANALYSIS-0004", "이미 종료된 분석입니다."),
	INVALID_SCORE(HttpStatus.INTERNAL_SERVER_ERROR, "ANALYSIS-0005", "분석 점수 데이터가 올바르지 않습니다."),
	INVALID_EXECUTION_TIME(HttpStatus.INTERNAL_SERVER_ERROR, "ANALYSIS-0006", "분석 처리 시각이 올바르지 않습니다."),
	STEP_NOT_PENDING(HttpStatus.CONFLICT, "ANALYSIS-0007", "대기 중인 분석 단계에서만 가능한 작업입니다."),
	STEP_NOT_PROCESSING(HttpStatus.CONFLICT, "ANALYSIS-0008", "진행 중인 분석 단계만 종료할 수 있습니다."),
	STEP_ALREADY_FINISHED(HttpStatus.CONFLICT, "ANALYSIS-0009", "이미 종료된 분석 단계입니다."),
	INVALID_RESULT_DETAIL(HttpStatus.INTERNAL_SERVER_ERROR, "ANALYSIS-0010", "분석 상세 결과가 올바르지 않습니다."),
	SCORE_NOT_RECORDED(HttpStatus.CONFLICT, "ANALYSIS-0011", "점수 산정이 완료된 분석만 결과 리포트를 생성할 수 있습니다."),
	INVALID_REPORT_GENERATION_TRANSITION(HttpStatus.CONFLICT, "ANALYSIS-0012", "결과 리포트 생성 단계의 상태 전이가 올바르지 않습니다."),
	STALE_REPORT_GENERATION_ATTEMPT(HttpStatus.CONFLICT, "ANALYSIS-0013", "현재 결과 리포트 생성 시도만 처리할 수 있습니다."),
	ANALYSIS_NOT_FOUND(HttpStatus.NOT_FOUND, "ANALYSIS-0014", "분석 기록을 찾을 수 없습니다."),
	ANALYSIS_IN_PROGRESS(HttpStatus.CONFLICT, "ANALYSIS-0015", "진행 중인 분석 기록은 삭제할 수 없습니다."),
	REQUEST_KEY_CONFLICT(HttpStatus.CONFLICT, "ANALYSIS-0016", "사용할 수 없는 분석 요청 키입니다."),
	ACTIVE_ANALYSIS_EXISTS(HttpStatus.CONFLICT, "ANALYSIS-0017", "이미 진행 중인 분석이 있습니다."),
	INPUT_NOT_READY(HttpStatus.CONFLICT, "ANALYSIS-0018", "분석에 필요한 보고서 접수가 완료되지 않았습니다."),
	SUCCESSFUL_ANALYSIS_EXISTS(HttpStatus.CONFLICT, "ANALYSIS-0019", "이 본문에는 이미 완료된 분석이 있습니다."),
	EXECUTION_VERSIONS_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "ANALYSIS-0020", "분석 실행 버전 설정이 준비되지 않았습니다."),
	INVALID_PROGRESS_EVENT(HttpStatus.UNPROCESSABLE_CONTENT, "ANALYSIS-0021", "분석 단계와 진행 이벤트의 내용이 일치하지 않습니다."),
	INVALID_FINISHED_SNAPSHOT(HttpStatus.UNPROCESSABLE_CONTENT, "ANALYSIS-0022", "분석 종료 결과가 올바르지 않습니다."),
	ANALYSIS_STEPS_INCOMPLETE(HttpStatus.INTERNAL_SERVER_ERROR, "ANALYSIS-0023", "분석 단계가 누락됐습니다."),
	ANALYSIS_DISPATCH_MISSING(HttpStatus.INTERNAL_SERVER_ERROR, "ANALYSIS-0024", "분석 진행 확인을 예약할 전송 작업이 없습니다."),
	ANALYSIS_RESULT_UNAVAILABLE(HttpStatus.CONFLICT, "ANALYSIS-0025", "조회할 수 있는 분석 결과가 없습니다."),
	REPORT_GENERATION_UNAVAILABLE(HttpStatus.CONFLICT, "ANALYSIS-0026", "리포트 생성이 생략되거나 취소됐습니다."),
	ANALYSIS_RETRY_UNAVAILABLE(HttpStatus.CONFLICT, "ANALYSIS-0027", "현재 상태에서는 분석을 재시도할 수 없습니다.");

	private final HttpStatus httpStatus;
	private final String code;
	private final String message;

	@Override
	public Level getLogLevel() {
		return httpStatus.is5xxServerError() ? Level.ERROR : Level.INFO;
	}
}
