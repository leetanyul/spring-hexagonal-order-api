# 상품·주문·결제 API

[README](../README.md) · [Swagger 열기](http://localhost:18081/swagger-ui/index.html) · [IDE 실행](ide.md) · [OpenAPI JSON](http://localhost:18081/v3/api-docs)

구매자가 상품을 주문하면 서버가 재고를 확보하고 금액을 계산한다. 바로 결제하거나 재고를 예약한 뒤 결제할 수 있다. 한 주문에 한 종류의 상품을 담으며 결제와 전액 환불은 모의 결제사가 처리한다.

[첫 주문](#첫-주문) · [계정과 세션](#계정과-세션) · [상품](#상품) · [주문](#주문) · [결제와 환불](#결제와-환불) · [관리자 복구](#관리자-복구) · [오류 확인](#오류-확인)

## 첫 주문

아래 표의 모든 업무 경로 앞에 `/api/v1`을 붙인다. 예를 들어 로그인은 `POST /api/v1/sessions`다.

1. [Swagger](http://localhost:18081/swagger-ui/index.html)에서 `POST /sessions`를 연다. [실행 방식별 데모 계정과 암호 확인 방법](../README.md#swagger에서-첫-결제)에 따라 구매자로 로그인한다.
2. **Authorize**에 `accessToken` 값만 넣는다. `GET /products`에서 재고가 있는 상품의 `id`와 `stock`을 기록한다.
3. `POST /orders`의 **Idempotency-Key** 헤더에 새로운 UUID를 넣는다. 아래 `productId`를 조회한 상품 ID로 바꾸고 실행한다.

```json
{
  "productId": "00000000-0000-4000-8000-000000000001",
  "quantity": 1,
  "autoPay": true,
  "scenario": "SUCCESS"
}
```

4. `201`과 `state=PAID`가 반환되면 응답의 `id`를 보관한다. 이 값이 **주문 ID**다. 결제 결과가 `202`이면 먼저 해당 주문을 다시 조회한다.
5. 같은 헤더와 본문으로 다시 호출한다. 결제 완료 상태라면 `200`과 같은 주문 ID가 반환된다. 헤더를 유지한 채 수량만 바꾸면 `409 IDEMPOTENCY_CONFLICT`다.
6. `POST /orders/{id}/refunds`에 주문 ID를 넣고 실행한다. `REFUNDED`를 확인한 뒤 `GET /products/{id}`에 **상품 ID**를 넣어 재고를 비교한다.

<details>
<summary>Compose에서 PowerShell로 로그인부터 환불까지 실행하기</summary>

```powershell
$base = 'http://127.0.0.1:18081/api/v1'
$password = (docker compose exec -T api cat /run/order/demo.password).Trim()
$credentials = @{email='buyer@example.test'; password=$password} | ConvertTo-Json
$pair = Invoke-RestMethod "$base/sessions" -Method Post -ContentType application/json -Body $credentials
$auth = @{Authorization="Bearer $($pair.accessToken)"}
$item = @(Invoke-RestMethod "$base/products" -Headers $auth | ForEach-Object { $_ } | Where-Object { $_.stock -gt 0 })[0]
if (!$item) { throw '재고가 있는 상품이 필요합니다.' }
$headers = $auth + @{'Idempotency-Key'=[guid]::NewGuid().ToString()}
$body = @{productId=$item.id; quantity=1} | ConvertTo-Json
$order = Invoke-RestMethod "$base/orders" -Method Post -Headers $headers -ContentType application/json -Body $body
$order
Invoke-RestMethod "$base/orders/$($order.id)/refunds" -Method Post -Headers $auth
Invoke-RestMethod "$base/sessions/current" -Method Delete -Headers $auth
```

갱신은 `POST /api/v1/sessions/refresh`에 `{"refreshToken":"발급된 값"}`을 보내고 새 쌍으로 교체한다. 이미 쓴 갱신 토큰을 보내면 해당 세션의 접근·갱신 토큰이 함께 무효화된다.

</details>

## 계정과 세션

| 메서드와 경로 | 하는 일 | 입력과 결과 |
|---|---|---|
| `POST /users` | 구매자 계정을 새로 등록한다. | `email`, `password`(12~128자) → `201` 사용자 ID |
| `POST /sessions` | 이메일과 비밀번호를 검증하고 세션을 발급한다. | `email`, `password` → `200`, `accessToken`·`refreshToken`·`expiresIn` |
| `POST /sessions/refresh` | 갱신 토큰을 한 번 사용해 토큰 쌍을 교체한다. | `{"refreshToken":"<현재 갱신 토큰>"}` → `200` 새 토큰 쌍 |
| `DELETE /sessions/current` | 현재 기기의 로그인 세션을 폐기한다. | 인증 필요, 본문 없이 호출 → `204` |

가입·로그인·갱신은 액세스 토큰 없이 호출한다. 갱신 후에는 두 토큰을 모두 새 값으로 교체한다. 이미 사용한 갱신 토큰을 다시 보내면 해당 세션이 무효화된다.

## 상품

| 메서드와 경로 | 하는 일 | 권한과 결과 |
|---|---|---|
| `GET /products` | 주문할 상품의 ID, 이름, 단가, 남은 재고를 ID순으로 조회한다. | 로그인 → `200` 상품 배열 |
| `GET /products/{id}` | 주문 전후에 같은 상품의 단가와 재고를 확인한다. | 로그인 → `200` 상품 상세 |
| `POST /products` | 원화 단가와 초기 재고를 지정해 상품을 등록한다. | ADMIN → `201` 생성된 상품 |

등록 예시　`{"name":"데스크 매트","unitPrice":12000,"stock":10}`

이름은 공백만으로 구성할 수 없으며 최대 100자다. 단가는 1~10억 원, 재고는 0~10억 개다.

## 주문

| 메서드와 경로 | 하는 일 | 입력과 결과 |
|---|---|---|
| `POST /orders` | 재고를 확보하고 주문을 생성한다. 기본값으로 즉시 결제한다. | 로그인, 요청 키와 주문 본문 필수. 신규 성공 `201`, 기존 성공 `200`, 처리 중 `202` |
| `GET /orders` | 로그인한 본인의 주문을 최신순으로 조회한다. | `200` 주문 배열 |
| `GET /orders/{id}` | 특정 주문의 수량, 총액, 상태, 예약 만료 시각과 복구 진행 상황을 조회한다. | 주문자 또는 ADMIN → `200` 주문 영수증 |

**목록 조회**　상품·주문·관리자 확인 목록은 `page=0`부터 시작하고 최대 10000까지 지정한다. 페이지당 최대 50건이며 결과가 없으면 빈 배열을 받는다.

### 주문 요청값

| 위치 | 필드 | 사용 방법 |
|---|---|---|
| 헤더 | `Idempotency-Key` | 구매자별 요청 식별용 UUID. 응답을 받지 못해 재전송할 때는 같은 키와 본문을 유지한다. 새 주문에는 새 키를 쓴다. |
| 본문 | `productId` | 상품 조회에서 얻은 UUID |
| 본문 | `quantity` | 1~1000개. 주문 금액은 서버가 단가와 수량으로 계산한다. |
| 본문 | `autoPay` | `true`(기본)는 즉시 결제, `false`는 재고만 예약한다. |
| 본문 | `scenario` | 기본 `SUCCESS`. 실패 모의 기능이 꺼진 환경에서 다른 값을 보내면 `400`이다. |

실패 모의 기능을 켠 개발 환경에서는 `DECLINE`으로 결제 거절, `SLOW`로 응답 지연, `RETRY_ONCE`로 첫 시도 결과 불명, `TIMEOUT_AFTER_COMMIT`으로 결제 원장 기록 직후 응답 유실을 재현한다.

## 결제와 환불

주문자와 관리자가 **주문 ID**를 경로에 넣어 호출한다. 세 작업 모두 요청 본문은 비워 둔다.

| 메서드와 경로 | 언제 사용하는가 | 성공 결과 |
|---|---|---|
| `POST /orders/{id}/payments` | `autoPay=false`로 만든 `RESERVED` 주문을 만료 전에 결제한다. | `200 PAID`, 예약한 재고를 추가로 차감하지 않는다. |
| `POST /orders/{id}/cancellations` | 결제 전 예약을 취소한다. | `200 CANCELLED`, 재고를 복원한다. |
| `POST /orders/{id}/refunds` | 결제 완료 주문을 전액 환불한다. | `200 REFUNDED`, 재고를 복원한다. |

### 재고와 응답을 함께 확인하는 법

다른 요청이 없는 테스트 상품의 최초 재고가 10개이고 주문 수량이 1개라면 다음과 같다.

| 상황 | 상태 | 남은 재고 |
|---|---|---|
| 예약 생성 후 결제 대기 | `RESERVED` | 9 |
| 결제 승인 또는 같은 주문의 승인 재요청 | `PAID` | 9 |
| 결제 전 취소 또는 예약 만료 | `CANCELLED` / `EXPIRED` | 10 |
| 결제 거절 | `DECLINED` | 10 |
| 결제 후 전액 환불 또는 같은 환불 재요청 | `REFUNDED` | 10 |
| 결제 후 환불 거절 | `REFUND_DECLINED` | 9 |

결제·환불 요청에 `202`가 오면 결과가 확정되지 않았다. 새 주문을 만들지 말고 기존 주문을 조회해 `state`를 확인한다. `PAYING`과 `REFUNDING`에서는 자동 복구가 진행될 수 있다. `recoveryAttempts`는 복구 작업자가 처리 권한을 얻은 횟수이고 `nextRecoveryAt`은 다음 복구 예정 시각이다.

## 관리자 복구

| 메서드와 경로 | 하는 일 | 결과 |
|---|---|---|
| `GET /recovery-reviews` | 자동 복구가 멈춘 `PAYMENT_REVIEW` 또는 `REFUND_REVIEW` 주문을 조회한다. | ADMIN → `200`, 오래된 변경부터 표시 |
| `POST /orders/{id}/recovery-attempts` | 원장과 주문을 대조한 후 해당 주문을 복구 대상으로 다시 등록한다. | ADMIN, 본문 없음 → `202` 접수. 검토 대상이 아니면 `409` |

재등록 뒤에는 주문 상세에서 최종 결과를 확인한다. [수동 확인과 재처리 절차](troubleshooting.md#수동-확인과-재처리)를 따른다.

## 오류 확인

| 응답 | 다음 조치 |
|---|---|
| `401` / `403` | 현재 액세스 토큰의 유효성과 관리자 권한을 확인한다. |
| `404 NOT_FOUND` | 상품 ID와 주문 ID를 구분하고 주문 소유자를 확인한다. |
| `409 OUT_OF_STOCK` | 상품을 다시 조회해 남은 재고를 확인한다. |
| `409 IDEMPOTENCY_CONFLICT` | 재시도라면 최초 요청을 그대로 보내고, 별도 주문이라면 새 키를 사용한다. |
| `409 RESERVATION_EXPIRED` / `INVALID_TRANSITION` | 주문 상세에서 만료 시각과 현재 상태를 확인한다. |
| `422 PAYMENT_DECLINED` / `REFUND_DECLINED` | 응답의 `orderId`로 거절된 작업과 재고를 확인한다. |

**상태 확인**　[GET /actuator/health](http://localhost:18081/actuator/health)에서 `status=UP`을 확인한다. 문제 응답의 `traceId`로 요청을 추적할 수 있다.

[전체 오류 규칙](conventions.md) · [상태 전이와 동시성](architecture.md) · [테스트 절차](testing.md)
