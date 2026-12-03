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
	ISSUE_CARDS_UNAVAILABLE(HttpStatus.CONFLICT, "ISSUE-0010", "저장된 분석 결과에서 이슈 카드를 구성할 수 없습니다."),
	ISSUE_GROUP_NOT_FOUND(HttpStatus.NOT_FOUND, "ISSUE-0011", "이슈 카드를 찾을 수 없습니다."),
	ISSUE_DETAIL_UNAVAILABLE(HttpStatus.CONFLICT, "ISSUE-0012", "저장된 이슈 상세 결과를 조회할 수 없습니다."),
	ISSUE_SOURCE_UNAVAILABLE(HttpStatus.CONFLICT, "ISSUE-0013", "이슈에 연결된 분석 당시 원문을 조회할 수 없습니다.");

	private final HttpStatus httpStatus;
	private final String code;
	private final String message;

	@Override
	public Level getLogLevel() {
		return httpStatus.is5xxServerError() ? Level.ERROR : Level.INFO;
	}
}
