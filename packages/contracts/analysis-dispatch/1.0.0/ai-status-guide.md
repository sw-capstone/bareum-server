# AI 서버의 분석 상태 조회 API

Spring이 접수 응답을 놓치거나 분석 진행 콜백이 끊겼을 때 `GET /internal/v1/analyses/{analysisId}/status`를 호출한다. AI는 해당 ID로 저장한 최신 상태를 읽어서 반환한다. 같은 ID를 여러 번 조회해도 검사가 새로 시작되거나 결과가 소진되지 않아야 한다. [OpenAPI](openapi.json)

## 요청과 응답

- Spring은 `Authorization: Bearer <BAREUM_AI_INTERNAL_API_TOKEN>`을 전송한다. AI가 Spring으로 콜백을 보낼 때는 별도의 콜백 토큰을 사용한다.
- 정상 응답은 HTTP `200`이고 `Content-Type: application/json`이다. 본문의 `analysisId`는 요청 경로의 ID와 같아야 한다. 아래 시각은 모두 UTC 예시다.
- GET은 분석 한 건의 현재 상태를 반환한다. 콜백의 `eventId`와 `eventType`은 보내지 않는다. 종료 콜백을 만들 때 `snapshot`에 넣은 객체를 GET 응답 본문으로 그대로 반환하면 된다.
- 접수와 상태 조회가 같은 저장 데이터를 사용해야 한다. AI가 접수 내역을 저장한 뒤 `202`를 응답하면, 바로 다음 GET에서도 해당 작업을 찾을 수 있어야 한다. 같은 ID와 같은 입력으로 POST가 재전송되면 기존 작업을 유지하고 `202`를 반환한다. 같은 ID에 다른 입력이 오면 `409`를 반환한다.

### 대기 중

아직 시작한 단계가 없으면 빈 배열을 보낸다.

```json
{"analysisId": 42, "status": "QUEUED", "steps": []}
```

### 실행 중

`steps`에는 현재까지 상태가 정해진 단계들을 각각 한 번씩 담는다. 이미 끝난 단계도 함께 보내야 Spring이 놓친 콜백을 복구할 수 있다. 대기 중인 단계는 생략한다. 아래 예에서는 구조 검사를 마쳤고 규정 검사를 진행 중이다.

```json
{
  "analysisId": 42,
  "status": "RUNNING",
  "steps": [
    {"stepCode": "STRUCTURE", "status": "SUCCEEDED", "startedAt": "2026-12-01T01:00:00Z", "finishedAt": "2026-12-01T01:00:08Z"},
    {"stepCode": "REGULATION", "status": "PROCESSING", "startedAt": "2026-12-01T01:00:09Z"}
  ]
}
```

### 검사 종료

종료 시에는 AI 담당 단계 6개의 최종 상태와 전체 종료 시각을 한 번에 보낸다. 각 단계의 종료 시각은 전체 종료 시각 이하여야 한다. 결과 리포트를 만드는 `REPORT_GENERATION` 단계는 Spring이 관리한다.

```json
{
  "analysisId": 42,
  "status": "SUCCEEDED",
  "finishedAt": "2026-12-01T01:02:00Z",
  "steps": [
    {"stepCode": "STRUCTURE", "status": "SUCCEEDED", "startedAt": "2026-12-01T01:00:00Z", "finishedAt": "2026-12-01T01:00:08Z"},
    {"stepCode": "REGULATION", "status": "SUCCEEDED", "startedAt": "2026-12-01T01:00:09Z", "finishedAt": "2026-12-01T01:00:30Z"},
    {"stepCode": "EXPRESSION", "status": "SUCCEEDED", "startedAt": "2026-12-01T01:00:30Z", "finishedAt": "2026-12-01T01:00:50Z"},
    {"stepCode": "CONSISTENCY", "status": "SUCCEEDED", "startedAt": "2026-12-01T01:00:50Z", "finishedAt": "2026-12-01T01:01:10Z"},
    {"stepCode": "SUGGESTION", "status": "SUCCEEDED", "startedAt": "2026-12-01T01:01:10Z", "finishedAt": "2026-12-01T01:01:40Z"},
    {"stepCode": "SCORING", "status": "SUCCEEDED", "startedAt": "2026-12-01T01:01:40Z", "finishedAt": "2026-12-01T01:02:00Z"}
  ],
  "result": {
    "totalScore": 93.5,
    "areaResults": [
      {"areaCode": "STRUCTURE", "deductionScore": 0},
      {"areaCode": "REGULATION", "deductionScore": 4},
      {"areaCode": "EXPRESSION", "deductionScore": 2.5},
      {"areaCode": "CONSISTENCY", "deductionScore": 0}
    ],
    "issueGroups": []
  }
}
```

| 전체 상태 | 실패 사유와 결과 |
| --- | --- |
| `SUCCEEDED` | 6개 단계 모두 성공. 총점과 4개 영역의 결과를 포함한다. |
| `PARTIAL_FAILED` | 전체 `failureCode`, `failureReason`과 확보한 `result`가 필수다. 시작한 영역의 결과만 담고, 채점에 성공한 경우에만 총점을 보낸다. |
| `FAILED` | 전체 `failureCode`, `failureReason`이 필수다. 확보한 결과가 있으면 `result`에 담고, 없으면 생략할 수 있다. |
| `CANCELLED` | 실패 사유를 생략한다. Spring은 취소 상태와 시각을 기록하고 점수와 영역 결과를 저장하지 않는다. |

진행 중인 단계는 `startedAt`, 성공 또는 실패한 단계는 `startedAt`과 `finishedAt`이 필요하다. 실패 단계에는 비어 있지 않은 `failureCode`(최대 30자)와 `failureReason`도 보낸다. 건너뛴 단계(`SKIPPED`)는 `finishedAt`만 보낸다. 취소 단계(`CANCELLED`)는 `finishedAt`이 필수이며 실제 시작했다면 `startedAt`도 보낸다. 종료 스냅샷에는 진행 중인 단계를 포함할 수 없다.

`result`를 보내면 `areaResults`와 `issueGroups`는 배열이어야 한다. 영역별 상세 결과는 해당 항목의 `resultDetail`에 담을 수 있다. 총점과 감점은 소수점 이하 두 자리까지 저장할 수 있다.

종료 콜백과 상태 복구 응답은 같은 `result.validationCoverage`를 사용한다. 예를 들어 전체 검사 대상이 10건이고 판정 완료가 8건, 판단 보류가 2건이면 `{"totalChecks": 10, "evaluatedChecks": 8, "undeterminedChecks": 2}`를 보낸다. 전체 대상이 0건으로 확인되면 세 값 모두 0을 보낸다. 전체 대상 수를 모르거나 집계 정보가 없으면 필드를 생략하거나 `null`로 보낸다.

## 접수 기록이 없거나 조회할 수 없을 때

| AI 상황 | 반환할 응답 | Spring 동작 |
| --- | --- | --- |
| 해당 ID를 접수한 기록이 없음을 확인했다 | `404 application/json`, 본문 `{"error":{"code":"ANALYSIS_NOT_ACCEPTED"}}` | 접수 여부가 불명확했던 작업만 같은 입력으로 다시 POST할 수 있다. 이미 접수를 확인했다면 자동 처리를 멈추고 확인 대상으로 남긴다. |
| 저장소 장애 등으로 지금 상태를 읽을 수 없다 | `503`. 더 긴 대기가 필요하면 `Retry-After`에 초 또는 HTTP 날짜를 지정한다. | 접수 후에는 기본 5분 뒤에 GET을 재시도한다. 더 긴 `Retry-After`를 받으면 그 시각까지 기다린다. |
| 인증 토큰이 잘못됐거나 권한이 없다 | `401` 또는 `403` | 자동 처리를 멈추고 인증 설정을 확인한다. |

Spring은 일반 `404`, 다른 분석 ID, 알 수 없는 상태, 필수 필드가 빠진 응답을 받으면 해당 건을 확인 대상으로 남긴다. 분석이 실패했다고 기록하거나 새 분석을 시작하지 않는다.

콜백 전송과 GET 응답은 같은 단계 상태와 종료 결과를 사용한다. 콜백 전달이 실패해도 AI에 저장된 검사 결과는 GET으로 다시 읽을 수 있어야 한다. Spring은 새 단계 콜백을 반영할 때마다 다음 조회를 기본 5분 뒤로 미룬다. [콜백 발송과 재시도 정책](../../../../docs/decisions/analysis-progress-api.md)
