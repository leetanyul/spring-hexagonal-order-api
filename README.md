# 주문·결제 API | Spring Boot와 헥사고날 아키텍처

[![CI](https://github.com/leetanyul/spring-hexagonal-order-api/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/leetanyul/spring-hexagonal-order-api/actions/workflows/ci.yml)

재고가 100개 남은 상품에 주문 1,000건이 몰리면 어떻게 될까? **승인 100건, 품절 900건, 잔여 재고 0개**를 확인하고, 실제로 모의 결제 원장에도 승인 100건만 남았는지 SQL로 대조했다.

Java 17 · Spring Boot 3.5 · Spring Security · JPA / JDBC · PostgreSQL 16 · Flyway · Redis 7.4

[주문 처리 코드](src/main/java/dev/sandbox/order/application/OrderService.java) · [경합 테스트](perf/stock.js) · [원장 대조 SQL](perf/audit.sql) · [측정 기록](docs/performance.md)

## 결제 결과를 확신할 수 없을 때

한 주문은 상품 한 종류를 담는다. 승인과 전액 환불은 별도 트랜잭션을 사용하는 모의 결제 게이트웨이가 처리한다.

| 상황 | 처리 방식 | 확인할 결과 |
|---|---|---|
| 같은 주문을 두 번 전송 | 구매자와 `Idempotency-Key` 조합으로 기존 요청을 찾는다. | 같은 본문이면 기존 주문을 반환하고, 수량 등을 바꾸면 409를 반환한다. |
| 마지막 상품을 동시에 주문 | 재고 차감과 주문 저장을 한 트랜잭션에 묶고 결제 호출 전에 잠금을 해제한다. | 재고가 음수가 되지 않는다. |
| 승인 뒤 응답 유실 | 주문 ID로 모의 원장을 다시 확인한다. 결과가 미확정이면 202를 반환하고 복구 작업이 이어받는다. | 승인된 상품이 재판매되지 않는다. |
| 명시적 결제 거절 | 주문을 `DECLINED`로 변경하고 수량을 돌려놓는다. | 422와 주문 ID를 반환한다. |

## 로컬 실행

Docker Engine과 Compose v2가 필요하다. `.env`를 만들지 않아도 비밀번호와 서명 키가 로컬 볼륨에 생성된다. 최초 빌드에는 Maven 의존성 다운로드가 필요하다.

```sh
git clone https://github.com/leetanyul/spring-hexagonal-order-api.git
cd spring-hexagonal-order-api
docker compose up -d --build --wait
docker compose ps
curl -fsS http://127.0.0.1:18081/actuator/health
```

API만 루프백 `18081`에 노출한다. `.env.example`을 `.env`로 복사해 포트를 바꿀 수 있다. `docker compose down`은 데이터를 유지한다. 재실행 시 같은 계정을 사용하며 데모 상품의 재고를 덮어쓰지 않는다.

### Swagger에서 첫 결제

1. [Swagger UI](http://127.0.0.1:18081/swagger-ui/index.html)에서 `POST /api/v1/sessions`를 연다. [OpenAPI JSON](http://127.0.0.1:18081/v3/api-docs)도 제공한다.
2. `buyer@example.test`와 `docker compose exec -T api cat /run/order/demo.password`로 확인한 로컬 비밀번호를 입력한다. 상품을 만들 때는 `admin@example.test`와 같은 데모 비밀번호로 로그인한다. 화면이나 로그를 공유할 때 자격 증명을 가린다.
3. 응답의 `accessToken` 값만 **Authorize**에 넣는다. `GET /api/v1/products`에서 상품 ID를 복사한다.
4. `POST /api/v1/orders`에 새 UUID 형식의 `Idempotency-Key` 헤더와 상품 ID, 수량 1을 넣는다. `scenario`는 `SUCCESS`, `autoPay`는 true로 둔다. 201과 PAID가 반환된다. 같은 키로 재전송하면 200과 같은 주문 ID가 반환된다.
5. `POST /api/v1/orders/{id}/refunds`로 환불하고 상품을 다시 조회한다. 수량이 원래대로 복구된다. 미결제 취소를 시험하려면 새 키로 `autoPay=false` 주문을 만들고 `/cancellations`를 호출한다.

<details>
<summary>PowerShell로 로그인부터 환불까지 실행하기</summary>

```powershell
$base = 'http://127.0.0.1:18081/api/v1'
$password = (docker compose exec -T api cat /run/order/demo.password).Trim()
$credentials = @{email='buyer@example.test'; password=$password} | ConvertTo-Json
$pair = Invoke-RestMethod "$base/sessions" -Method Post -ContentType application/json -Body $credentials
$auth = @{Authorization="Bearer $($pair.accessToken)"}
$item = @(Invoke-RestMethod "$base/products" -Headers $auth | ForEach-Object { $_ })[0]
$headers = $auth + @{'Idempotency-Key'=[guid]::NewGuid().ToString()}
$body = @{productId=$item.id; quantity=1} | ConvertTo-Json
$order = Invoke-RestMethod "$base/orders" -Method Post -Headers $headers -ContentType application/json -Body $body
$order
Invoke-RestMethod "$base/orders/$($order.id)/refunds" -Method Post -Headers $auth
Invoke-RestMethod "$base/sessions/current" -Method Delete -Headers $auth
```

갱신은 `POST /api/v1/sessions/refresh`에 `{"refreshToken":"발급된 값"}`을 보내고 새 쌍으로 교체한다. 이미 쓴 갱신 토큰을 보내면 해당 세션의 접근·갱신 토큰이 함께 무효화된다.

</details>

## 설계와 검증

[주문 도메인](src/main/java/dev/sandbox/order/domain/Order.java)은 상태 전이를 결정한다. [출력 포트](src/main/java/dev/sandbox/order/application/port/out)는 주문 저장, 인증 세션, 결제를 분리한다. [ArchUnit 테스트](src/test/java/dev/sandbox/order/ArchitectureTest.java)가 의존 방향을 검사한다.

```mermaid
flowchart LR
  W[REST · Spring Security] --> I[입력 포트]
  S[OrderService · AuthService] -.구현.-> I
  S --> D[Order · Product · Identity]
  S --> O[출력 포트]
  P[JPA · JDBC] -.구현.-> O
  R[Redis · JWT] -.구현.-> O
  G[모의 결제] -.구현.-> O
  P --> DB[(PostgreSQL)]
  G --> DB
  R --> Cache[(Redis)]
```

### 자동 결제의 커밋 지점

```mermaid
sequenceDiagram
  participant C as 구매자
  participant S as 주문 서비스
  participant DB as PostgreSQL
  participant PG as 모의 PG
  C->>S: 주문과 요청 키
  S->>DB: 사용자별 키 잠금과 재전송 확인
  S->>DB: 재고 차감과 PAYING 저장 후 커밋
  S->>PG: 주문 ID로 승인
  PG->>DB: 승인 원장 독립 커밋
  alt 승인 또는 거절 확정
    PG-->>S: 원장 결과
    S->>DB: 주문 잠금 후 상태 변경, 거절이면 재고 복원
    S-->>C: 201 또는 422
  else 응답 불명
    S->>PG: 같은 주문 ID로 다시 확인
    S-->>C: 여전히 불명이면 202
    S->>DB: 복구 작업이 미확정 주문 재조회
  end
```

### 데이터 모델

```mermaid
erDiagram
  users ||--o{ orders : places
  products ||--o{ orders : reserves
  orders ||--o{ payments : records
  users {
    uuid id PK
    varchar email UK
    varchar password_hash
    varchar role
  }
  products {
    uuid id PK
    varchar name
    bigint unit_price
    int stock
    bigint version
  }
  orders {
    uuid id PK
    uuid user_id FK
    uuid product_id FK
    uuid request_key
    int quantity
    bigint amount
    varchar state
  }
  payments {
    uuid id PK
    uuid order_id FK
    varchar operation
    varchar outcome
    bigint amount
  }
```

구매자별 요청 키와 주문별 결제 작업에 각각 복합 유일 제약을 둔다. 금액은 원 단위 정수다. 전체 필드와 제약은 [Flyway 마이그레이션](src/main/resources/db/migration/V1__orders.sql)을 따른다.

### 두 잠금 전략의 실측 결과

Windows에서 실행 JAR, 전용 PostgreSQL·Redis, k6를 같은 PC에서 구동했다. 매회 다른 주문 키 1,000개와 새 상품을 사용했다.

| 전략 | 3회 모두 확인한 결과 | 주문 지연 p95의 회차 중앙값 |
|---|---|---:|
| 비관적 잠금 | 승인 100 · 품절 900 · 잔여 0 | 469.99 ms |
| 낙관적 갱신 | 승인 100 · 품절 900 · 잔여 0 | 509.84 ms |

재시도 횟수를 관리할 필요가 없는 비관적 잠금을 기본으로 선택했다. 회차별 편차가 커서 이 수치만으로 두 방식의 성능 차이를 일반화하기 어렵다. [원본 측정 기록](docs/performance.md)에 초기 연결 실패와 최종 빌드의 예열 전 결과도 남겼다.

- [테스트 절차](docs/testing.md)에서 JUnit·ArchUnit 19건과 HTTP 통합 20건을 두 모드에서 각각 통과했다. JaCoCo 기준 라인 94.32%, 분기 80.11%다.
- [결제 설계](docs/adr/0001-consistency.md)와 [세션 정책](docs/adr/0002-sessions.md)에서 선택 이유를 설명한다. Redis 장애 시 인증 요청은 차단된다.
- 수동 예약 자동 만료, 부분 환불, 외부 PG 정산은 범위에 포함하지 않았다.

[상태 전이](docs/architecture.md) · [API 명세](docs/conventions.md) · [인증](docs/security.md) · [문제 해결](docs/troubleshooting.md) · [기여 방법](CONTRIBUTING.md)
