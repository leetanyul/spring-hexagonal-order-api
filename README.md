# 재고 100개에 주문 1,000건이 들어오면

**Spring Hexagonal Order API**는 주문이 몰리거나 결제 응답이 사라졌을 때 재고와 결제 원장이 일치하는지 직접 검증할 수 있는 주문 서비스다. 한 주문은 상품 한 종류로 구성되고 결제는 모의 게이트웨이에서 처리한다.

| 확인 항목 | 실제 결과 |
|---|---|
| k6 동시 주문 | 두 잠금 전략을 각각 3회 실행했다. 매회 1,000건 중 100건 승인, 900건 품절, 잔여 0개, 승인 원장 100건. 최종 JAR에서도 같은 정합성 확인 |
| 잠금 비교 | p95의 회차 중앙값은 비관적 잠금 469.99 ms, 낙관적 갱신 509.84 ms |
| Java 검증 | JUnit·ArchUnit 19건과 HTTP 통합 20건 통과. JaCoCo 라인 94.32%, 분기 80.11% |
| 실행 환경 | Windows에서 실행 JAR, PostgreSQL, Redis, k6를 직접 구동했다. Docker 엔진이 없어 Compose 구성 문법만 검증했다. |

[측정 과정과 실패 기록](docs/performance.md) · [설계](docs/architecture.md) · [인증](docs/security.md) · [API 규칙](docs/conventions.md) · [검증 방법](docs/testing.md)

## 시작

Docker와 Compose v2 환경에서 저장소 루트에서 실행한다. `.env`를 만들지 않아도 비밀번호와 서명 키가 로컬 볼륨에 생성된다. 최초 빌드에는 Maven 의존성 다운로드가 필요하다.

```sh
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

### PowerShell에서 한 번에 실행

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

## 구조

Java 17, Spring Boot 3.5.16, Spring Security, Hibernate JPA, PostgreSQL 16, Flyway, Redis 7.4를 사용한다. 포트와 도메인의 의존 방향을 ArchUnit으로 검증한다.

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

## 설계 선택과 한계

- [재고와 결제 분리](docs/adr/0001-consistency.md)에서 잠금 방식을 비교한다. 기본값은 비관적 잠금이다. 확정 거절은 즉시 재고를 복구하고, 응답 유실은 원장 결과를 재확인한다.
- [세션 정책](docs/adr/0002-sessions.md)은 즉시 폐기와 Redis 의존성 사이의 선택을 설명한다. Redis 장애가 발생하면 인증을 차단한다.
- 수동 예약 자동 만료와 부분 환불은 제공하지 않는다. 실제 PG와 외부 정산이 필요한 서비스에는 추가 대사 절차가 필요하다. [상태 전이와 복구 한계](docs/architecture.md)를 참고한다.

## 더 확인하기

- [테스트와 CI](docs/testing.md)에서 두 잠금 전략으로 검증하고 JaCoCo 리포트를 확인할 수 있다.
- [성능 재현](docs/performance.md)에서 k6와 SQL로 주문·원장 일치를 검증할 수 있다.
- [환경 설정과 문제 해결](docs/troubleshooting.md)에서 독립 JAR 실행과 전용 인프라 연결 방법을 확인할 수 있다.
- [기여 방법](CONTRIBUTING.md)과 [작업 규칙](AGENTS.md)에 변경 전 확인 사항을 정리했다.
