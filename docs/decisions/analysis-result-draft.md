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

아래는 `ANALYSIS_FINISHED` 콜백에서 **`snapshot.result`만 발췌한 정상 완료 예시**다. `issueGroups`는 심각도 집계를 설명하기 위한 기존 형식이다. 새 AI 연동에는 아래 ISSUE-001 절의 상세 카드 형식을 사용한다. 전체 종료 상태와 종료 시각, 단계별 상태는 `snapshot.status`, `snapshot.finishedAt`, `snapshot.steps`에 담는다. [AI 종료 스냅샷 계약](../../packages/contracts/analysis-dispatch/1.0.0/openapi.json)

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

부분 실패(`PARTIAL_FAILED`)나 실패(`FAILED`)면 이슈 카드 목록과 같은 기준으로 **성공한 검사 영역의 이슈만** 센다. 실패하거나 건너뛴 영역에서 나온 이슈는 카드에 표시하지 않으므로 건수에도 넣지 않는다. 이때 이슈에 `areaCode`가 없거나 알 수 없는 값이면 걸러낼 수 없으므로 `severityCounts`는 `null`이다.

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

## ISSUE-007 문장 카드의 원문 위치 연결

**결정** — 문장 범위(`SENTENCE`)의 `targetId`는 백엔드가 분석 요청에 담아 보낸 문장의 `unit.id`를 그대로 사용한다. 이 ID를 찾는 후처리는 `bareum-ai`에서 구현할 예정이다.

RMA 파일럿의 `doc_82c755cafcb47780_b0009`에서는 한 문장 안의 두 구절에 각각 `PURPOSE`와 `EXECUTION` 라벨을 붙였다. 이 파일에는 블록 ID와 선택한 구절이 있고, 서버가 발급한 문장 ID는 없다. 기존 라벨링 방식을 유지하면서 분석 결과를 조립할 때 구절을 서버 문장에 연결한다.

1. **AI 서버**는 이슈가 가리키는 블록 또는 표 셀 안에서 근거 구절(`quote`)의 범위를 구한다. 구절이 반복되면 `occurrence`로 해당 위치를 구분한다. 범위는 요청 본문의 `text` 기준 유니코드 코드 포인트로 맞춘다. 시작 위치는 포함하고 끝 위치는 제외한다.
2. 같은 블록 또는 셀의 `units[]`에서 근거 범위 전체를 포함하는 문장을 찾는다. 한 문장으로 특정되면 그 `unit.id`를 종료 결과의 `snapshot.result.issueGroups[].targetId`에 넣는다. 여러 문장에 걸치거나 위치를 특정할 수 없는 근거의 처리 방식은 후속 계약에서 정한다.
3. **백엔드**는 받은 `targetId`가 해당 분석에 사용한 본문의 문장 ID인지 검증한다. 같은 `targetId`를 가리키는 카드가 둘 이상이면 종료 결과 전체를 `422 ANALYSIS-0022`로 거절한다. 문장·문단·절 모두 위치 하나에 카드 한 장이며, 위치가 없는 `DOCUMENT` 카드만 여러 장일 수 있다. 서버는 카드를 합치지 않는다. 문장이 속한 블록 또는 셀의 `sourceRefs`로 PDF 표시 위치를 연결한다.

**연동 확인 예시** — 요청 본문의 두 번째 문장 “만족도 조사를 진행했다.” 안에서 이슈가 발견되면 `targetId`는 `10000000-0000-4000-8000-000000000006`이어야 한다. 이 문장의 서로 다른 두 구절에서 이슈가 발견돼도 두 이슈는 같은 문장 카드에 담긴다. [문장 ID와 범위가 포함된 요청 본문 예시](../../packages/contracts/report-content/1.0.0/examples/pdf.example.json)

## ISSUE-001 이슈 상세 결과 계약

**2026-12-03 계약 확정.** AI는 종료 콜백의 `snapshot.result.issueGroups[]`와 상태 복구 응답의 `result.issueGroups[]`에 같은 상세 카드를 보낸다. 백엔드는 개별 이슈와 근거, 수정안을 저장한다. 프론트는 카드 목록에서 받은 ID로 `GET /api/v1/issue-groups/{groupId}`를 호출한다. [공개 응답 계약](../../packages/contracts/analysis/1.0.0/openapi.json) [ISSUE-001 API 명세](https://app.notion.com/p/3da04af60ca88005ae19fef90bc45ed4)

- **문장과 카드.** AI는 같은 `unit.id`에서 발견한 이슈를 카드 하나의 `issues[]`에 모은다. 같은 위치(`targetId`)의 카드가 둘 이상이면 백엔드는 종료 결과를 거절하고, 카드의 `summary`는 한 줄 문장 하나로 그대로 노출한다. 백엔드는 분석 당시 본문에서 원문과 PDF 위치를 찾는다. 상세 조회에는 ISSUE-007 목록에서 반환한 `groupId`를 사용한다.
- **판정과 근거.** 각 이슈는 `areaCode`, `severity`, 짧은 설명 `title`, 판정 사유 `reason`을 갖는다. `evidences[]`에는 해당 판정에 사용한 근거 유형, 출처, 인용 위치, 인용문, 원문 링크를 담는다. 확인된 근거가 없으면 `[]`, 근거는 있지만 공개 링크가 없으면 해당 근거의 `sourceUrl`을 `null`로 보낸다.
- **판단보류.** `UNDETERMINED` 이슈의 `reason`에는 AI가 판정할 수 없었던 이유를, `reviewGuidance`에는 사용자가 확인할 자료나 기준을 적는다. 예를 들어 지침의 목표치를 찾지 못했다면 어느 연도의 지침에서 어떤 기준을 확인해야 하는지 안내한다. 별도 확인사항이 없는 일반 이슈는 `reviewGuidance: null`로 보낸다.
- **수정안.** 문장 카드의 `suggestion`은 모든 이슈를 고려한 제안 하나다. `generationType`은 규칙 기반이면 `RULE`, 모델이 작성했으면 `LLM`이다. `changes`에는 항목 하나를 담고 `replacement`에 **수정 후 문장 전체**를 적는다. 문장 외 범위이거나 제안할 수정안이 없으면 `suggestion: null`을 명시한다. 상세 조회 시 원문은 그대로 표시한다.

AI팀은 내부 OpenAPI의 `components.schemas.IssueDetailGroupInput`으로 새 카드를 검증할 수 있다. 같은 스키마의 `examples[0]`은 띄어쓰기 이슈와 규칙 기반 수정안을, `examples[1]`은 한 문장 안의 수치 오류(`HIGH`)와 지침 확인 필요(`UNDETERMINED`)를 보여 준다. 기존 ISSUE-007 카드처럼 `suggestion` 키 자체가 없는 결과는 목록용 형식으로 계속 수신한다. [AI 종료 결과 스키마와 예시 두 개](../../packages/contracts/analysis-dispatch/1.0.0/openapi.json)
