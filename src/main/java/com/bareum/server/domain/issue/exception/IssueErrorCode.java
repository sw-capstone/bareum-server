package com.bareum.server.domain.issue.exception;

import org.slf4j.event.Level;
import org.springframework.http.HttpStatus;

import com.bareum.server.global.exception.code.BaseErrorCode;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public enum IssueErrorCode implements BaseErrorCode {
	INVALID_CHANGES(HttpStatus.INTERNAL_SERVER_ERROR, "ISSUE-0002", "이슈 변경 데이터가 올바르지 않습니다."),
	INVALID_GROUP_TARGET(HttpStatus.INTERNAL_SERVER_ERROR, "ISSUE-0009", "이슈 그룹의 대상 범위와 ID가 올바르지 않습니다."),
	ISSUE_CARDS_UNAVAILABLE(HttpStatus.CONFLICT, "ISSUE-0010", "저장된 분석 결과에서 이슈 카드를 구성할 수 없습니다.");

	private final HttpStatus httpStatus;
	private final String code;
	private final String message;

	@Override
	public Level getLogLevel() {
		return httpStatus.is5xxServerError() ? Level.ERROR : Level.INFO;
	}
}
