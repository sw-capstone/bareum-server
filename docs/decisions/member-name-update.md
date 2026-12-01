# 회원 이름 변경 API

- 관련 이슈: [#81](https://github.com/sw-capstone/bareum-server/issues/81)
- 범위: 이메일·Google 가입 회원의 바름 표시 이름 변경. 이메일·인증 수단·Google 프로필은 변경하지 않는다.

## 요청과 응답

`PATCH /api/v1/members/me/name`

```http
Authorization: Bearer <Access Token>
Content-Type: application/json
```

```json
{"name": "바름 사용자"}
```

- 회원가입과 같은 `@NotBlank`, `@Size(max = 255)`와 NUL(U+0000) 금지 검증을 적용한다. 검증된 입력값을 그대로 저장한다.
- 대상 회원은 인증된 본인으로 고정한다. 요청에 회원 ID나 이메일을 추가해도 다른 회원이나 이메일을 수정하지 않는다.
- 성공: `204 No Content`, 본문 없음, `Cache-Control: no-store`. 프론트는 성공 후 표시 이름을 갱신하거나 기존 `GET /api/v1/auth/me`로 조회한다.
- 잘못된 이름·본문(NUL 포함): `400`, 기존 공통 ProblemDetail 응답.
- Bearer 토큰 무효·만료·폐기·제한 회원, 또는 유효한 CSRF 쿠키·헤더를 보냈으나 인증이 없으면 `401 AUTH-0017`이다. Bearer와 CSRF 토큰을 모두 생략하면 CSRF 검사에서 먼저 차단되어 `403 AUTH-0018`이다.
- Bearer 인증으로 호출하므로 기존 보안 설정을 재사용한다. Refresh 쿠키만으로는 변경할 수 없다. 이름 변경으로 토큰을 재발급하거나 기존 로그인을 종료하지 않는다.

## 저장과 연동

- 기존 JPA `MemberRepository.findByIdForUpdate()`로 회원 행을 잠그고 활성 상태·탈퇴 여부를 다시 확인한 뒤 `Member.changeName()`을 호출한다. 상태 확인과 저장은 한 트랜잭션이며, 같은 회원의 다른 변경과 충돌하지 않도록 기존 회원 잠금 기준을 따른다.
- 별도 SQL·저장소·이름 정규화 규칙·DB 마이그레이션·환경변수는 추가하지 않는다.
- 프론트는 이름 편집·저장과 상단 사용자 이름 갱신을 연결한다. 이메일은 수정 불가다. Google 재로그인 시 바름 이름을 Google 이름으로 덮어쓰지 않는 기존 동작을 유지한다.
- 비밀번호 재설정·로그인 후 비밀번호 변경은 후속 PR로 분리한다. 실제 화면 연동은 리뷰·병합·배포 후 확인한다.
