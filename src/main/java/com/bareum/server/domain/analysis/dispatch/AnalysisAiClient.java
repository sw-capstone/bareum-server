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
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

import com.bareum.server.domain.analysis.enums.AnalysisStepCode;
import com.bareum.server.domain.analysis.exception.AnalysisException;
import com.bareum.server.domain.analysis.progress.AnalysisFinishedSnapshot;
import com.bareum.server.domain.analysis.progress.StepProgress;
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

	sealed interface Reply {
	}

	enum Receipt implements Reply {
		ACCEPTED,
		NOT_ACCEPTED
	}

	record Progress(
		List<StepProgress> steps
	) implements Reply {
	}

	record Finished(
		AnalysisFinishedSnapshot snapshot
	) implements Reply {
	}

	record Retry(
		String error,
		Instant retryAfter
	) implements Reply {
	}

	record Review(
		String error
	) implements Reply {
	}

	// 파싱된 보고서 JSON을 AI 서버로 POST
	Reply submit(String payload) throws InterruptedException {
		var request = request(analyses).header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(payload))
				.build();
		return exchange(request, null);
	}

	// 응답이나 콜백을 놓쳤을 때 AI에 저장된 최신 상태를 조회한다.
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
				return Receipt.ACCEPTED;
			}
			if (analysisId == null && status >= 200 && status < 300) {
				return new Retry("UNEXPECTED_RECEIPT_STATUS", null);
			}
			if (analysisId != null && (status == 200 || status == 404)) {
				return readStatus(response, analysisId);
			}
			return switch (status) {
				case 408, 429, 500, 502, 503, 504 -> retryable(response);
				default -> new Review("HTTP_" + status);
			};
		} catch (HttpTimeoutException exception) {
			return new Retry("TIMEOUT", null);
		} catch (IOException exception) {
			return new Retry("CONNECTION_ERROR", null);
		}
	}

	// 상태 조회 응답의 JSON을 읽고 해당 분석이 접수됐는지, 끝났는지 확인
	private Reply readStatus(HttpResponse<String> response, long analysisId) {
		String type = response.headers().firstValue("Content-Type").orElse("").split(";", 2)[0].strip();
		if (!type.equalsIgnoreCase("application/json")) {
			return new Review("INVALID_STATUS_RESPONSE");
		}
		try {
			JsonNode body = mapper.readTree(response.body());
			if (body != null && body.isObject()) {
				var id = body.path("analysisId");
				boolean sameId = id.isIntegralNumber() && id.canConvertToLong() && id.asLong() == analysisId;
				if (response.statusCode() == 404 && (id.isMissingNode() || sameId)
						&& "ANALYSIS_NOT_ACCEPTED".equals(body.at("/error/code").asString(""))) {
					return Receipt.NOT_ACCEPTED;
				}
				if (response.statusCode() == 200 && sameId) {
					return switch (body.path("status").asString("")) {
						case "QUEUED", "RUNNING" -> readProgress(body);
						case "SUCCEEDED", "PARTIAL_FAILED", "FAILED", "CANCELLED" -> {
							var snapshot = mapper.treeToValue(body, AnalysisFinishedSnapshot.class);
							snapshot.validateFor(analysisId);
							yield new Finished(snapshot);
						}
						default -> new Review("UNKNOWN_AI_STATUS");
					};
				}
			}
		} catch (JacksonException | AnalysisException ignored) {
			// 잘못된 본문이나 프록시의 일반 404는 미접수의 근거가 될 수 없다.
		}
		return new Review("INVALID_STATUS_RESPONSE");
	}

	private Reply readProgress(JsonNode body) {
		var steps = body.path("steps");
		if (!steps.isArray() || ("QUEUED".equals(body.path("status").asString()) && !steps.isEmpty())) {
			return new Review("INVALID_STATUS_RESPONSE");
		}
		var seen = EnumSet.noneOf(AnalysisStepCode.class);
		var observed = new ArrayList<StepProgress>();
		for (var node : steps) {
			var step = mapper.treeToValue(node, StepProgress.class);
			if (step == null || !seen.add(step.stepCode())) {
				return new Review("INVALID_STATUS_RESPONSE");
			}
			observed.add(step);
		}
		return new Progress(observed);
	}

	// 일시 오류 응답에서 에러 사유와 서버가 요청한 재시도 시각을 꺼낸다.
	private Reply retryable(HttpResponse<String> response) {
		String error = "HTTP_" + response.statusCode();
		String header = response.headers().firstValue("Retry-After").orElse("").strip();
		if (header.isEmpty()) {
			return new Retry(error, null);
		}
		if (header.matches("[0-9]+")) {
			try {
				return new Retry(error, clock.instant().plusSeconds(Integer.parseInt(header)));
			} catch (NumberFormatException ignored) {
				return new Review("RETRY_AFTER_OUT_OF_RANGE");
			}
		}
		try {
			Instant after = ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
			return new Retry(error, after);
		} catch (DateTimeParseException ignored) {
			return new Retry(error, null);
		}
	}
}
