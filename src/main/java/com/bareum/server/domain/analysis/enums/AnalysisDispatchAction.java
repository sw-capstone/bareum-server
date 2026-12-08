package com.bareum.server.domain.analysis.enums;

public enum AnalysisDispatchAction {
	SUBMIT, // 분석 요청을 AI 서버에 전송
	CHECK_ACCEPTANCE, // 앞선 요청이 AI에 접수됐는지 확인한 뒤 재전송 여부를 판단
	CHECK_PROGRESS, // AI가 접수한 분석의 진행 상태 조회
	REVIEW_REQUIRED // 자동 재시도를 종료하고 운영자 확인 대기
}
