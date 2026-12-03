# 분석 종료 결과와 검증 커버리지 집계 기준

| 항목 | 내용 |
| --- | --- |
| 상태 | 백엔드 구현 초안 확정. AI 결과 샘플로 재검토 예정 |
| 결정일 | 2026-12-03 |
| 소유 역할 | 백엔드. AI 담당자와 검사 상태 매핑 협의 |
| 관련 작업 | [서버 #89](https://github.com/sw-capstone/bareum-server/issues/89), [ANALYSIS-003 분석 결과 집계 조회](https://app.notion.com/p/3da04af60ca880088734f99cfa2375b1) |

## 결정과 이유

AI는 종료 콜백의 `snapshot.result`에 분석 결과를 담아 보낸다. 백엔드는 개별 이슈의 심각도를 세고, AI가 보낸 검사 건수로 검증 커버리지를 계산한다. 한 카드에 여러 이슈가 들어갈 수 있고, 통과한 검사는 이슈 목록에 나타나지 않으므로 두 집계는 서로 다른 데이터를 사용한다.

## AI가 보내는 종료 결과

아래는 `ANALYSIS_FINISHED` 콜백에서 **`snapshot.result`만 발췌한 정상 완료 예시**다. 전체 종료 상태와 종료 시각, 단계별 상태는 기존처럼 `snapshot.status`, `snapshot.finishedAt`, `snapshot.steps`에 담는다. 기존 결과 필드는 `totalScore`, `areaResults`, `issueGroups`이며, 이 초안에서 `validationCoverage`를 추가한다. [기존 AI 종료 스냅샷 계약](../../packages/contracts/analysis-dispatch/1.0.0/openapi.json)

```json
{
  "totalScore": 95,
  "areaResults": [
    { "areaCode": "STRUCTURE", "deductionScore": 0 },
    { "areaCode": "REGULATION", "deductionScore": 5 },
    { "areaCode": "EXPRESSION", "deductionScore": 0 },
    { "areaCode": "CONSISTENCY", "deductionScore": 0 }
  ],
  "issueGroups": [
    {
      "issues": [
        { "severity": "HIGH" },
        { "severity": "LOW" }
      ]
    }
  ],
  "validationCoverage": {
    "totalChecks": 10,
    "evaluatedChecks": 8,
    "undeterminedChecks": 2
  }
}
```

### 종료 상태별 처리

| AI 종료 상태 | 결과 처리 |
| --- | --- |
| `SUCCEEDED` | AI의 6개 단계가 모두 성공했다. 총점과 4개 영역의 결과를 보낸다. 검사 건수 집계가 없으면 `result.validationCoverage`는 `null`이다. |
| `PARTIAL_FAILED` | `snapshot.failureCode`, `snapshot.failureReason`과 확보한 `result`를 보낸다. 실제 시작한 영역만 담고, 점수 산정이 성공했을 때만 총점을 채운다. 실패한 영역 때문에 전체 검사 대상 수를 알 수 없으면 커버리지는 `null`이다. |
| `FAILED` | `snapshot.failureCode`와 `snapshot.failureReason`을 보낸다. 확보한 결과가 있으면 담고, 없으면 `result`는 `null`이다. |
| `CANCELLED` | `result`는 `null`로 보낸다. 백엔드는 취소 상태와 시각을 기록한다. |

## ANALYSIS-003에서 보여줄 값

**심각도별 건수**는 백엔드가 `issueGroups[].issues[].severity`를 순회하며 집계한다. 개별 이슈마다 `HIGH`, `MEDIUM`, `LOW`, `UNDETERMINED` 중 하나를 갖는다. 위 예시는 카드 1개에 이슈 2개가 있으므로 HIGH 1건, MEDIUM 0건, LOW 1건, UNDETERMINED 0건이다.

**검증 커버리지**는 전체 검사 대상 중 통과 또는 위반으로 판정을 끝낸 비율이다. 규칙 하나를 대상 하나에 적용하면 검사 1건으로 센다. 같은 규칙을 문장 세 개에 각각 적용하면 3건이다.

| 필드 | 의미 |
| --- | --- |
| `totalChecks` | 문서에서 검사해야 하는 전체 건수. 판단 보류를 포함하고 적용 대상이 없는 검사(`not_applicable`)는 제외한다. |
| `evaluatedChecks` | 통과 또는 위반으로 판정한 건수. |
| `undeterminedChecks` | 판단을 보류한 검사 건수. 심각도가 `UNDETERMINED`인 이슈의 수는 이슈 목록에서 별도로 센다. |
| `coverageRate` | 백엔드가 조회 시 계산하는 백분율. 계산식은 `evaluatedChecks / totalChecks × 100`이다. |

위 종료 결과를 받은 경우 `GET /api/v1/analyses/{analysisId}/result` 응답의 커버리지는 다음과 같다. 통과 6건과 위반 2건을 합쳐 판정 완료가 8건이고, 판단 보류 2건은 분모에 포함된다.

```json
{
  "validationCoverage": {
    "totalChecks": 10,
    "evaluatedChecks": 8,
    "undeterminedChecks": 2,
    "coverageRate": 80
  }
}
```

화면에는 **검증 커버리지 80%** 와 함께 **전체 10건 중 8건 판정 완료, 2건 판단 보류**로 표시할 수 있다.

| 조회 시점의 데이터 | 응답 |
| --- | --- |
| 검사 대상이 0건으로 확인됨 | 세 건수는 모두 `0`, `coverageRate`는 `null` |
| 기존 저장 결과에 검사 건수가 없거나 전체 대상 수를 알 수 없음 | `validationCoverage: null`. 확보한 다른 결과는 반환 |

## 적용과 재검토

백엔드는 AI 샘플이 준비되기 전에도 이 초안을 기준으로 `ANALYSIS-003` 구현을 시작할 수 있다. 종료 콜백과 AI 상태 복구 조회에서 같은 검사 건수 3개를 읽어 저장한다. [기존 진행 및 복구 결정](analysis-progress-api.md)

AI팀의 정상 완료 및 부분 실패 샘플이 준비되면 다음 두 가지를 확인한다.

1. 근거 부족이나 조회 실패 등으로 검사를 수행할 수 없는 상태(`not_executable`) 중 어떤 경우를 판단 보류(`undeterminedChecks`)로 세는가?
2. 일부 검사 영역이 실패해도 해당 영역을 포함한 문서 전체의 검사 대상 수(`totalChecks`)를 알 수 있는가? 전체 대상 수를 알 수 없으면 `validationCoverage`는 `null`로 반환한다.

샘플을 확인한 뒤 초안과 다른 부분만 내부 계약과 양쪽 구현에 반영한다.
