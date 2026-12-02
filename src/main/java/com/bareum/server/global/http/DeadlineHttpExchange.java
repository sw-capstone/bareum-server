package com.bareum.server.global.http;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;

@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class DeadlineHttpExchange {
	/** 본문 수신 완료까지 하나의 기한으로 기다리고 시간 초과나 인터럽트 시 원래 HTTP 요청을 취소한다. */
	public static HttpResponse<String> send(HttpClient client, HttpRequest request, Duration budget)
			throws IOException, InterruptedException {
		long started = System.nanoTime();
		var pending = client.sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
		try {
			long remainingNanos = budget.toNanos() - (System.nanoTime() - started);
			if (remainingNanos <= 0) {
				throw new TimeoutException();
			}
			return pending.get(remainingNanos, TimeUnit.NANOSECONDS);
		} catch (TimeoutException exception) {
			pending.cancel(true);
			throw new HttpTimeoutException("HTTP response deadline exceeded");
		} catch (InterruptedException exception) {
			pending.cancel(true);
			throw exception;
		} catch (ExecutionException exception) {
			if (exception.getCause() instanceof IOException failure) {
				throw failure;
			}
			if (exception.getCause() instanceof RuntimeException failure) {
				throw failure;
			}
			if (exception.getCause() instanceof Error failure) {
				throw failure;
			}
			throw new IOException("HTTP exchange failed");
		}
	}
}
