package com.bareum.server.domain.analysis.service.query;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.context.request.async.DeferredResult;

import com.bareum.server.domain.analysis.dto.response.AnalysisStatusResponse;
import com.bareum.server.domain.analysis.exception.AnalysisErrorCode;
import com.bareum.server.domain.analysis.exception.AnalysisException;
import com.bareum.server.domain.analysis.progress.AnalysisProgressChanged;
import com.bareum.server.domain.analysis.repository.ReportAnalysisStepRepository;

@Service
public class AnalysisStatusService {
	private final ReportAnalysisStepRepository steps;
	private final long timeoutMillis;
	private final Map<Long, Set<Waiter>> waiters = new HashMap<>();

	public AnalysisStatusService(
		ReportAnalysisStepRepository steps,
		@Value("${analysis.status.poll-timeout}") Duration timeout
	) {
		this.steps = steps;
		this.timeoutMillis = timeout.toMillis();
		if (timeoutMillis < 1) {
			throw new IllegalArgumentException("분석 상태 조회 대기 시간은 1ms 이상이어야 합니다.");
		}
	}

	private record Waiter(
		long memberId,
		long version,
		DeferredResult<ResponseEntity<AnalysisStatusResponse>> result
	) {
	}

	public DeferredResult<ResponseEntity<AnalysisStatusResponse>>
			get(long memberId, long analysisId, Long afterVersion) {
		var result = new DeferredResult<ResponseEntity<AnalysisStatusResponse>>(timeoutMillis);
		if (afterVersion == null) {
			result.setResult(ResponseEntity.ok(read(memberId, analysisId)));
			return result;
		}

		var waiter = new Waiter(memberId, afterVersion, result);
		result.onCompletion(() -> unregister(analysisId, waiter));
		result.onTimeout(() -> {
			try {
				var latest = read(memberId, analysisId);
				result.setResult(latest.version() == afterVersion ? ResponseEntity.noContent().build()
						: ResponseEntity.ok(latest));
			} catch (RuntimeException failure) {
				result.setErrorResult(failure);
			}
		});
		// 조회보다 먼저 등록해야 첫 SELECT와 대기 시작 사이에 커밋된 변경도 받을 수 있다.
		synchronized (waiters) {
			waiters.computeIfAbsent(analysisId, key -> new HashSet<>()).add(waiter);
		}
		try {
			var current = read(memberId, analysisId);
			if (current.version() != afterVersion) {
				result.setResult(ResponseEntity.ok(current));
				unregister(analysisId, waiter);
			}
		} catch (RuntimeException failure) {
			unregister(analysisId, waiter);
			throw failure;
		}
		return result;
	}

	private AnalysisStatusResponse read(long memberId, long analysisId) {
		var rows = steps.findOwnedStatus(memberId, analysisId);
		if (rows.isEmpty()) {
			throw new AnalysisException(AnalysisErrorCode.ANALYSIS_NOT_FOUND);
		}
		return AnalysisStatusResponse.from(analysisId, rows);
	}

	private void unregister(long analysisId, Waiter waiter) {
		synchronized (waiters) {
			waiters.computeIfPresent(analysisId, (key, pending) -> {
				pending.remove(waiter);
				return pending.isEmpty() ? null : pending;
			});
		}
	}

	@TransactionalEventListener
	public void afterCommit(AnalysisProgressChanged change) {
		List<Waiter> ready;
		synchronized (waiters) {
			var pending = waiters.get(change.analysisId());
			if (pending == null) {
				return;
			}
			ready = pending.stream().filter(waiter -> waiter.version() < change.version()).toList();
			pending.removeAll(ready);
			if (pending.isEmpty()) {
				waiters.remove(change.analysisId());
			}
		}
		if (!ready.isEmpty()) {
			// 커밋한 스레드가 DB 연결을 반환할 수 있도록 응답 조회는 별도로 실행한다.
			Thread.startVirtualThread(() -> ready.stream()
					.collect(Collectors.groupingBy(Waiter::memberId))
					.forEach((memberId, group) -> respond(memberId, change.analysisId(), group)));
		}
	}

	private void respond(long memberId, long analysisId, List<Waiter> group) {
		try {
			var response = ResponseEntity.ok(read(memberId, analysisId));
			group.forEach(waiter -> waiter.result().setResult(response));
		} catch (RuntimeException failure) {
			group.forEach(waiter -> waiter.result().setErrorResult(failure));
		}
	}
}
