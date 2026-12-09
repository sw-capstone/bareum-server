# 바름 백엔드 서버

바름은 공공보고서의 구조, 규정, 표현, 문서 내부 정합성을 점검하는 서비스입니다. 사용자는 계획보고서나 결과보고서를 업로드하고, 점검에서 발견한 문제와 그 근거, 수정 제안을 확인할 수 있습니다.

`bareum-server`는 사용자 인증부터 보고서 접수, 분석 진행 상태 관리, 결과 리포트 조회까지 담당합니다. 문서 파싱과 AI 분석은 `bareum-ai`에 요청하고, 프론트엔드 `bareum-web`에 진행 상태와 결과를 제공합니다.

## 주요 기능

| 기능 | 설명 |
| --- | --- |
| 인증과 회원 관리 | 이메일 인증, 이메일 및 Google 로그인, 토큰 갱신, 회원 정보 관리 |
| 보고서 접수 | PDF, HWPX, DOCX 파일 업로드와 PDF 미리보기 |
| 분석 진행 | 분석 시작, 진행 상태 조회, 취소 및 재시도. 검사 실패 시 다시 분석하고, 리포트 생성만 실패한 경우에는 리포트만 다시 생성 |
| 분석 결과 조회 | 종합 점수와 영역별 결과, 이슈별 판정 사유와 근거, 수정 제안 조회 |
| 내 분석 기록 | 완료된 결과 리포트를 파일명으로 검색하고 최신순으로 조회. 리포트를 다시 열거나 업로드한 보고서와 연결된 기록을 함께 삭제 |

## 인프라 구조

![바름 인프라 구조도. 가비아 DNS를 통한 서비스 접속, AWS 서울 리전의 서버와 저장소, GitHub Actions에서 EC2로 이어지는 배포 흐름](docs/architecture/assets/bareum-infrastructure.svg)

보고서를 업로드하면 Spring Boot가 원본을 비공개 S3 버킷에 저장합니다. PDF를 열 때는 브라우저가 Spring Boot에서 유효기간이 있는 서명된 URL을 발급받아 S3에서 직접 읽습니다.

## 로컬 실행

Temurin JDK 25와 PostgreSQL을 준비합니다. 서버는 Spring Boot 4.1.1과 Gradle Wrapper 9.7.1을 사용하며, CI에서는 PostgreSQL 18로 테스트합니다.

로컬 데이터베이스와 사용자를 만든 뒤, 저장소 루트에서 아래 명령을 실행합니다. DB 접속 정보는 로컬 환경에 맞게 변경합니다.

```bash
export DB_URL='jdbc:postgresql://localhost:5432/bareum'
export DB_USERNAME='로컬_DB_사용자명'
export DB_PASSWORD='로컬_DB_비밀번호'
export EMAIL_VERIFICATION_HASH_SECRET="$(openssl rand -base64 32)"
export EMAIL_VERIFICATION_OUTBOX_ENABLED=false

./gradlew bootRun
```

다른 터미널에서 `curl http://localhost:8080/health`를 실행해 `{"status":"ok"}`가 반환되면 [Scalar](http://localhost:8080/scalar)에서 API를 확인할 수 있습니다. 위 설정은 메일 발송을 끈 예시입니다. 파일 업로드와 분석까지 실행하려면 S3, 문서 파서, AI 서버 연결 설정이 필요합니다.

## API 및 개발 문서

- [Scalar API 문서](http://localhost:8080/scalar) — 로컬 서버에서 API별 요청과 응답을 확인하고 직접 호출할 수 있습니다.
- [API 계약](packages/contracts/) — 프론트엔드 및 AI 서버와 공유하는 OpenAPI와 JSON Schema를 확인할 수 있습니다.
- [보고서 분석 흐름](docs/product/report-analysis-flow.md) — 업로드부터 결과 리포트 생성까지의 과정과 실패 시 처리 방식을 설명합니다.
- [개발 가이드](docs/guide/development-guide.md) — 코드 포맷, 검증 방법, PR 작성 절차를 정리했습니다.
- [배포 가이드](docs/guide/deployment-guide.md) — 환경변수 설정과 서버 배포 절차를 정리했습니다.
