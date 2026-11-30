package com.bareum.server.domain.analysis.dispatch;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

import com.bareum.server.global.http.DeadlineHttpExchange;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class AnalysisAiClient {
	private final HttpClient http;
	private final JsonMapper mapper;
	private final URI analyses;
	private final String token;
	private final Duration timeout;
	private final Clock clock;

	AnalysisAiClient(HttpClient http, JsonMapper mapper, URI baseUrl, String token, Duration timeout, Clock clock) {
		if (token == null || token.isBlank() || !token.chars().allMatch(c -> c > 32 && c < 127)
				|| timeout.isZero() || timeout.isNegative()) {
			throw new IllegalArgumentException("분석 AI 서비스 토큰과 양수 타임아웃이 필요합니다.");
		}
		this.http = http;
		this.mapper = mapper;
		this.analyses = baseUrl.resolve("/internal/v1/analyses");
		this.token = token;
		this.timeout = timeout;
		this.clock = clock;
	}

	enum Outcome {
		ACCEPTED,
		FINISHED,
		NOT_ACCEPTED,
		RETRY,
		REVIEW
	}

	record Reply(
		Outcome outcome,
		String error,
		Instant retryAfter
	) {
		static Reply of(Outcome outcome) {
			return new Reply(outcome, null, null);
		}
	}

	// 파싱된 보고서 JSON을 AI 서버로 POST
	Reply submit(String payload) throws InterruptedException {
		var request = request(analyses).header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(payload))
				.build();
		return exchange(request, null);
	}

	// 접수 응답이 유실되는 등 접수 여부가 불확실할 때 AI 서버에 상태를 GET으로 조회
	Reply check(long analysisId) throws InterruptedException {
		return exchange(request(URI.create(analyses + "/" + analysisId + "/status")).GET().build(), analysisId);
	}

	// 접수와 상태 조회에 공통으로 필요한 HTTP 요청 설정 만들기
	private HttpRequest.Builder request(URI uri) {
		return HttpRequest.newBuilder(uri)
				.timeout(timeout)
				.header("Authorization", "Bearer " + token)
				.header("Accept", "application/json");
	}

	// 요청을 실제로 보내고 HTTP 상태 코드에 따라 결과 분류
	private Reply exchange(HttpRequest request, Long analysisId) throws InterruptedException {
		try {
			var response = DeadlineHttpExchange.send(http, request, timeout);
			int status = response.statusCode();
			if (analysisId == null && status == 202) {
				return Reply.of(Outcome.ACCEPTED);
			}
			if (analysisId == null && status >= 200 && status < 300) {
				return new Reply(Outcome.RETRY, "UNEXPECTED_RECEIPT_STATUS", null);
			}
			if (analysisId != null && (status == 200 || status == 404)) {
				return receipt(response, analysisId);
			}
			return switch (status) {
				case 408, 429, 500, 502, 503, 504 -> retryable(response);
				default -> new Reply(Outcome.REVIEW, "HTTP_" + status, null);
			};
		} catch (HttpTimeoutException exception) {
			return new Reply(Outcome.RETRY, "TIMEOUT", null);
		} catch (IOException exception) {
			return new Reply(Outcome.RETRY, "CONNECTION_ERROR", null);
		}
	}

	// 상태 조회 응답의 JSON을 읽고 해당 분석이 접수됐는지, 끝났는지 확인
	private Reply receipt(HttpResponse<String> response, long analysisId) {
		String type = response.headers().firstValue("Content-Type").orElse("").split(";", 2)[0].strip();
		if (!type.equalsIgnoreCase("application/json")) {
			return new Reply(Outcome.REVIEW, "INVALID_STATUS_RESPONSE", null);
		}
		try {
			JsonNode body = mapper.readTree(response.body());
			if (body != null && body.isObject()) {
				var id = body.path("analysisId");
				boolean sameId = id.isIntegralNumber() && id.canConvertToLong() && id.asLong() == analysisId;
				if (response.statusCode() == 404 && (id.isMissingNode() || sameId)
						&& "ANALYSIS_NOT_ACCEPTED".equals(body.at("/error/code").asString(""))) {
					return Reply.of(Outcome.NOT_ACCEPTED);
				}
				if (response.statusCode() == 200 && sameId) {
					return switch (body.path("status").asString("")) {
						case "QUEUED", "RUNNING" -> Reply.of(Outcome.ACCEPTED);
						case "SUCCEEDED", "PARTIAL_FAILED", "FAILED", "CANCELLED" -> Reply.of(Outcome.FINISHED);
						default -> new Reply(Outcome.REVIEW, "UNKNOWN_AI_STATUS", null);
					};
				}
			}
		} catch (JacksonException ignored) {
			// 잘못된 본문이나 프록시의 일반 404는 미접수의 근거가 될 수 없다.
		}
		return new Reply(Outcome.REVIEW, "INVALID_STATUS_RESPONSE", null);
	}

	// 일시 오류 응답에서 에러 사유와 서버가 요청한 재시도 시각을 꺼낸다.
	private Reply retryable(HttpResponse<String> response) {
		String error = "HTTP_" + response.statusCode();
		String header = response.headers().firstValue("Retry-After").orElse("").strip();
		if (header.isEmpty()) {
			return new Reply(Outcome.RETRY, error, null);
		}
		if (header.matches("[0-9]+")) {
			try {
				return new Reply(Outcome.RETRY, error, clock.instant().plusSeconds(Integer.parseInt(header)));
			} catch (NumberFormatException ignored) {
				return new Reply(Outcome.REVIEW, "RETRY_AFTER_OUT_OF_RANGE", null);
			}
		}
		try {
			Instant after = ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
			return new Reply(Outcome.RETRY, error, after);
		} catch (DateTimeParseException ignored) {
			return new Reply(Outcome.RETRY, error, null);
		}
	}
}
