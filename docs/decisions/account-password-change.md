# 계정 설정의 비밀번호 변경

#29의 계정 설정 연결 작업. 비밀번호 저장·증명 소비·기존 로그인 무효화는 #83, 로그인 화면용 API는 #84를 재사용한다.

## 요청 계약

모든 계정 설정용 요청은 `Authorization: Bearer <Access Token>`으로 인증한다. 이메일·회원 ID·현재 비밀번호는 요청받지 않는다.

| 요청 | 본문 | 성공 응답 |
| --- | --- | --- |
| GET /api/v1/auth/me | 없음 | 기존 memberId·name·email에 hasPassword(boolean) 추가 |
| POST /api/v1/auth/password/email-verification | 없음 | 202, requestId·status·expiresIn·Location |
| POST /api/v1/auth/password/email-verification/resend | 없음 | 202, 발송 상태 응답과 Location |
| POST /api/v1/auth/password/email-verification/code | `{"code":"123456"}` | 200, verificationToken·expiresIn |
| PATCH /api/v1/auth/password | `{"verificationToken":"<인증 완료 증명>","password":"<새 비밀번호>"}` | 204, 본문 없음, 인증 쿠키 만료 |

- 발송 상태는 기존 `GET /api/v1/auth/email-verification/deliveries/{requestId}`를 사용한다. 프론트는 SENT 후 남은 인증번호 시간을 표시한다.
- 이메일·목적은 서버가 로그인한 회원과 PASSWORD_RESET으로 고정한다. 다른 이메일이나 회원 ID를 본문에 추가해도 대상을 변경할 수 없다. 확인·저장도 본인 이메일의 증명만 받는다.
- 기존 PASSWORD_RESET 발송·재발송·확인·제한 처리를 재사용한다. 같은 회원의 로그인 화면용 증명도 동일한 이메일·목적·최신·만료·미사용 검사를 통과하면 사용 가능하다. 별도 인증 목적이나 증명 저장소를 추가하지 않는다.
- hasPassword는 바름 로그인 비밀번호의 보유 여부다. Google 전용 계정은 false이며 서버에서도 발송·확인·저장을 거부한다. 비밀번호 해시 자체는 응답하지 않는다.
- 성공한 변경은 모든 기존 Access·Refresh를 무효화한다. 요청은 `credentials: include`로 보내 쿠키 삭제도 반영한다. 실패하면 쿠키를 삭제하거나 증명을 소비하지 않는다. 동일 비밀번호 거부 후에는 다른 값으로 재시도할 수 있다.

## 화면별 역할

- 이름 변경: 편집·저장 버튼, 이메일 수정 불가, 성공 문구와 상단 이름 갱신은 프론트에서 연결한다.
- 로그인 화면: 기존 #84의 이메일 입력·인증 → 새 비밀번호 저장 → 완료 안내·로그인 이동 버튼 흐름을 유지한다. 명칭은 ‘비밀번호 찾기’다.
- 계정 설정: 현재 비밀번호 입력 칸을 제거하고 본인 이메일을 수정 불가로 표시한다. 인증 완료 후 새 비밀번호·확인 입력을 허용한다.
- hasPassword=false이면 인증·변경 입력을 비활성화하고 ‘Google로 가입한 계정은 Google에서 비밀번호를 관리해 주세요.’라고 안내한다.
- 저장 성공 시 프론트의 Access·사용자 정보·증명을 지우고 ‘비밀번호가 변경되었습니다. 다시 로그인해 주세요’ 안내창을 표시한 뒤 3초 후 로그인 화면으로 이동한다. 서버는 대기나 화면 이동을 수행하지 않는다.
- 인증 실패·동일 비밀번호·저장 실패 시 완료 안내나 화면 이동 없이 오류를 표시한다. 비밀번호 확인 입력 비교와 버튼 활성화는 프론트의 역할이며, 서버도 증명·비밀번호 정책을 독립적으로 검증한다.

## 오류와 구현 경계

- Bearer와 CSRF를 모두 생략하면 403 AUTH-0018, 유효한 CSRF만 있거나 Bearer가 무효·만료·폐기된 경우 401 AUTH-0017이다.
- Google 전용은 400 AUTH-0003, 증명 무효·만료는 400 AUTH-0007 / AUTH-0013, 비밀번호 조건·현재와 동일은 400 AUTH-0012 / AUTH-0031이다. 발송·확인 실패 제한은 기존 429 응답을 사용한다.
- 변경 저장 실패는 기존 공통 예외 처리와 롤백을 따른다. 발송 접수 전에 설정 오류·발송 제한·Outbox 장애가 있으면 성공으로 표시하지 않는다.
- 이메일만 조회한 뒤 기존 발송 서비스를 호출하고, 저장은 회원 ID를 공통 서비스에 바로 전달한다. 저장 전에 Member 엔티티를 별도로 로딩해 잠금 시 최신 상태 검사를 방해하지 않는다.
- 환경변수·DB 마이그레이션·비밀번호 정책을 추가하지 않는다. 실제 프론트 연동 검증은 리뷰·병합·배포 후 세 기능을 함께 요청한다.

## 일괄 연동 시 전달할 항목

확인한 bareum-web main의 소비 코드 기준으로 다음 변경이 필요하다. 실제 배포 화면의 반영 여부는 별도 확인한다.

- currentUserSchema와 User 타입, authApi의 현재 사용자 반환값에 hasPassword를 연결한다. 현재 반환값은 name·email만 선택한다.
- 로그인 화면의 임시 POST /auth/password-reset 요청을 #84의 PATCH /api/v1/auth/password/reset으로 연결한다.
- 계정 설정의 password-change 미지원 안내와 임시 /account/password 요청을 위의 본인 전용 발송·확인·변경 API로 연결한다. 서버에 이메일이나 PASSWORD_CHANGE 목적을 전달하지 않는다.
- 세 기능의 편집·인증·저장 성공·실패 UI와 이름 갱신, 비밀번호 변경 후 로그인 정보 초기화·화면별 이동을 함께 검증한다.
