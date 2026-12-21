package com.bareum.server.domain.member.exception;

import org.slf4j.event.Level;
import org.springframework.http.HttpStatus;

import com.bareum.server.global.exception.code.BaseErrorCode;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public enum MemberErrorCode implements BaseErrorCode {
	PASSWORD_HASH_REQUIRED(HttpStatus.BAD_REQUEST, "MEMBER-0001", "로컬 가입에는 비밀번호가 필요합니다."),
	WITHDRAWAL_IN_PROGRESS_WORK(HttpStatus.CONFLICT, "MEMBER-0002", "진행 중인 작업이 있어서 탈퇴가 제한됩니다."),
	WITHDRAWAL_AUTHENTICATION_REQUIRED(HttpStatus.BAD_REQUEST, "MEMBER-0003", "현재 계정의 탈퇴용 본인 인증이 필요합니다.");

	private final HttpStatus httpStatus;
	private final String code;
	private final String message;

	@Override
	public Level getLogLevel() {
		return httpStatus.is5xxServerError() ? Level.ERROR : Level.INFO;
	}
}
