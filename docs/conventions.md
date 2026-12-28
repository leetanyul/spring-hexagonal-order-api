# 코드와 인터페이스 규칙

## Java

Java 25, 영어 식별자, 2칸 들여쓰기와 Google Java Style을 사용한다. `sh gradlew spotlessApply`로 포맷하고 `check`에서 Spotless와 Checkstyle을 검사한다. 도메인은 불변 값과 상태 전이를 담당하고 애플리케이션은 트랜잭션과 호출 순서를 정한다. 생성자 주입을 사용한다. 컨트롤러에 SQL, 재시도 또는 가격 계산을 두지 않는다. 주석은 구현만으로 알기 어려운 제약을 한국어로 남긴다.

## HTTP

`/api/v1` 아래 복수형 kebab-case 경로, JSON camelCase, UUID, ISO 8601 UTC 시각을 사용한다. 목록은 `page=0`부터 페이지당 최대 50건이다. 상품 가격은 1원부터 10억 원, 재고는 0부터 10억 개, 한 주문의 수량은 1부터 1,000개까지다. 주문 금액은 서버에서 계산한다.

| 메서드와 경로 | 접근 | 동작 |
|---|---|---|
| POST `/users` | 공개 | 이메일과 12~128자 비밀번호로 가입, 201 |
| POST `/sessions` | 공개 | 이메일·비밀번호로 로그인, 토큰 쌍과 expiresIn 반환 |
| POST `/sessions/refresh` | 공개 | refreshToken으로 회전, 새 쌍 반환 |
| DELETE `/sessions/current` | 인증 | 현재 세션 폐기, 204 |
| GET `/products`, `/products/{id}` | 인증 | 상품 목록·상세 |
| POST `/products` | ADMIN | name, unitPrice, stock으로 상품 생성 |
| POST `/orders` | 인증 | UUID 형식의 Idempotency-Key 헤더와 productId, quantity 필수 |
| GET `/orders` | 인증 | 자신의 주문만 최신순 조회 |
| GET `/orders/{id}` | 본인·ADMIN | 주문 영수증 |
| POST `/orders/{id}/payments` | 본인·ADMIN | 예약 승인 |
| POST `/orders/{id}/cancellations` | 본인·ADMIN | 미결제 예약 취소 |
| POST `/orders/{id}/refunds` | 본인·ADMIN | 결제 전액 환불 |

접두사 밖에서 공개하는 GET은 `/actuator/health`, `/swagger-ui.html`, `/swagger-ui/**`, `/v3/api-docs`와 그 하위 경로다.

생성 시 `autoPay`는 기본 true, `scenario`는 SUCCESS다. 동일한 요청을 재전송할 때 키를 유지한다. 최초 성공은 201, 재조회는 200, 결과 확인 중은 202다. 결제·취소·환불은 각 주문에서 한 번만 적용된다. 상태와 호환되지 않는 요청은 409다.

실패 응답은 [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457.html)의 `application/problem+json`을 사용한다. `code`로 분기하고 `traceId`와 `X-Trace-Id`로 로그를 찾는다. 400 INVALID_INPUT, 401 INVALID_CREDENTIALS, 403 FORBIDDEN, 404 NOT_FOUND, 409 ACCOUNT_EXISTS·OUT_OF_STOCK·IDEMPOTENCY_CONFLICT·INVALID_TRANSITION, 422 PAYMENT_DECLINED, 429 LOGIN_LIMIT, 503 UNAVAILABLE을 사용한다. 결제가 거절되면 응답에 `orderId`도 포함한다.

## PostgreSQL

복수형 snake_case 테이블, 단수형 snake_case 컬럼, UUID 기본 키 `id`, 참조 대상에 `_id`를 붙인 외래 키, `created_at`·`updated_at`을 사용한다. 운영 데이터 변경은 별도 검토가 필요한 작업이다. 기존 Flyway 파일은 그대로 두고 순번을 올린 마이그레이션을 추가한다. 유일성·범위·외래 키를 DB에서도 검사한다. 새 목록 조회는 실행 계획, 페이지 크기와 쿼리 수를 확인한다.

## 예약과 복구 계약

모든 시각은 UTC ISO 8601이다. 영수증에는 `expiresAt`, `recoveryAttempts`, `nextRecoveryAt`이 추가된다. 예약 기한은 `RESERVED`에서만, 다음 시각은 `PAYING`·`REFUNDING`에서만 값이 있다. 복구 시도 횟수는 현재 결제 또는 환불 작업에서 백그라운드 작업자가 획득한 처리 권한의 횟수다. 최초 호출과 그 안의 PG 재시도는 제외한다.

| 상태 | 같은 키로 주문 재전송 또는 같은 작업 재요청 | 재고 |
|---|---|---|
| RESERVED | 재전송 200, 최초 생성 201 | 예약 유지 |
| PAID | 승인 200, 최초 자동 승인 201 | 차감 유지 |
| CANCELLED / REFUNDED | 해당 동작 재요청 200 | 한 번만 복원 |
| PAYING / REFUNDING | 202, 다음 복구 시각 표시 | 유지 |
| PAYMENT_REVIEW / REFUND_REVIEW | 202, 자동 복구 중지, 관리자 확인 필요 | 유지 |
| DECLINED | 422 PAYMENT_DECLINED | 한 번만 복원 |
| REFUND_DECLINED | 422 REFUND_DECLINED | 원결제 유지, 복원 없음 |
| EXPIRED | 재전송·승인·취소 409 RESERVATION_EXPIRED | 한 번만 복원 |

거절·만료 문제 응답에는 `orderId`가 포함된다. 다른 상태 전이는 호환되지 않으면 409 INVALID_TRANSITION이다. 같은 키로 본문을 바꾸면 409 IDEMPOTENCY_CONFLICT가 우선한다. 상세·목록 GET은 저장된 상태를 200으로 돌려준다. 스케줄러가 아직 처리하지 못한 예약은 조회 시 `expiresAt`도 확인한다. 결제와 취소, 주문 재전송은 요청 시점에 기한을 다시 검사한다.

관리자는 `GET /api/v1/recovery-reviews?page=0`으로 수동 확인 건을 보고, 검토 후 `POST /api/v1/orders/{id}/recovery-attempts`를 본문 없이 보낸다. 수동 확인 상태만 202로 다시 등록하며 중복 등록은 409다. 미인증 401, 일반 사용자 403이다. [운영 절차](troubleshooting.md#수동-확인과-재처리)를 따른다.

모든 목록은 `page` 0~10000, 페이지당 최대 50건의 배열이며 범위를 넘으면 400, 마지막 페이지 뒤는 빈 배열이다. 상품은 ID순, 주문은 생성 시각·ID 내림차순, 수동 확인은 변경 시각·ID 오름차순이다. 변경 중인 목록의 오프셋은 이동할 수 있다.

예기치 않은 예외는 500 INTERNAL_ERROR다. 문제 응답의 `type`은 `urn:order:problem:` 아래 코드의 소문자 kebab-case, `title`·`detail`은 HTTP 상태 문구다. `status`는 숫자이며 `instance`는 생략될 수 있다. 헤더 `X-Trace-Id`는 로그의 `traceId` 및 `trace.id`와 같다. APM 표본으로 선택된 요청은 같은 값으로 검색한다. [Swagger](http://127.0.0.1:18081/swagger-ui/index.html)의 응답 예제와 [계약 변경 검사](testing.md#변경-검사)를 참고한다.
