# 주문·결제 API

재고 100개에 주문 1,000건이 몰리거나 결제 승인 직후 응답이 끊겨도 재고와 결제 원장을 일치시키는 Spring Boot 프로젝트입니다. **한 주문에 상품 한 종류**를 담고, 금액은 원 단위 정수로 계산합니다. 승인과 전액 환불은 모의 결제사가 처리하므로 실제 청구는 없습니다.

[API 사용 가이드](docs/api.md) · [첫 주문](docs/api.md#첫-주문) · [계정과 세션](docs/api.md#계정과-세션) · [결제와 환불](docs/api.md#결제와-환불) · [관리자 복구](docs/api.md#관리자-복구)

[![CI](https://github.com/leetanyul/spring-hexagonal-order-api/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/leetanyul/spring-hexagonal-order-api/actions/workflows/ci.yml)

**JDK 25 · Gradle Wrapper 9.9.4 · Spring Boot 4.0.11 · Spring Security · JPA/JDBC · PostgreSQL 16 · Redis 7.4**

## 설계와 검증 포인트

| 문제 | 구현과 선택 이유 |
|---|---|
| 마지막 재고를 여러 명이 주문 | PostgreSQL 행 잠금으로 재고 차감과 주문 저장을 묶습니다. 경합이 큰 상품에서 재시도 비용을 줄이기 위해 비관적 잠금을 기본으로 선택했습니다. [두 전략 비교](docs/performance.md) |
| 주문 버튼 중복 클릭 | 구매자와 `Idempotency-Key` 조합으로 요청을 직렬화합니다. 같은 요청은 기존 주문의 현재 상태를 반환하고, 본문이 바뀌면 `409`로 거부합니다. |
| 결제 승인 후 응답 유실 | 재고 트랜잭션을 커밋한 뒤 모의 PG를 호출합니다. 원장에서 주문과 작업별로 결과를 한 번만 기록합니다. 재호출 후에도 미확정이면 `202`를 반환하고 재고를 유지합니다. 복구가 다섯 번 실패하면 [관리자 확인](docs/api.md#관리자-복구)으로 넘깁니다. |
| 취소·만료·환불 경합 | `autoPay=false`로 예약한 재고는 취소하거나 기한이 지나면 한 번만 복원합니다. 기본 기한은 30분입니다. 결제 거절과 환불 성공은 복원하고, 환불 거절은 결제된 상태로 재고를 유지합니다. |
| 로그아웃과 토큰 재사용 | JWT 서명과 클레임을 검증하고 Redis에서 세션을 확인합니다. 갱신 토큰을 교체한 뒤 이전 토큰이 재사용되면 해당 세션을 폐기합니다. [인증 설계](docs/adr/0002-sessions.md) |

[주문 도메인](src/main/java/dev/sandbox/order/domain/Order.java)은 상태 전이를, [OrderService](src/main/java/dev/sandbox/order/application/OrderService.java)는 저장과 결제 호출 순서를 결정합니다. 웹·DB·결제 구현은 포트로 분리해 도메인을 Spring 없이 테스트하고 ArchUnit으로 의존 방향을 검사합니다.

<details>
<summary>헥사고날 구조 · 자동 결제 시퀀스 · ERD</summary>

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
    timestamptz expires_at
    int recovery_attempts
    timestamptz next_recovery_at
    uuid recovery_token
  }
  payments {
    uuid id PK
    uuid order_id FK
    varchar operation
    varchar outcome
    bigint amount
  }
```

[Flyway 마이그레이션](src/main/resources/db/migration) · [상태 전이와 경합 처리](docs/architecture.md) · [결제 설계 결정](docs/adr/0001-consistency.md)

</details>

## 실행하기

### 새로 복제한 환경에서 Docker Compose로 실행

Docker Engine과 Compose v2가 필요합니다. 최초 실행 시 전용 PostgreSQL과 Redis, 서명 키와 데모 암호를 준비하고 Flyway가 스키마를 적용합니다. 데모 구매자·관리자와 상품도 생성됩니다.

```sh
git clone https://github.com/leetanyul/spring-hexagonal-order-api.git
cd spring-hexagonal-order-api
docker compose up -d --build --wait
docker compose ps
curl -fsS http://127.0.0.1:18081/actuator/health
```

호스트에는 API만 루프백으로 노출합니다. 포트를 바꾸려면 [.env.example](.env.example)을 `.env`로 복사해 `API_PORT`를 지정하세요. `docker compose down`은 데이터를 보관한 채 서비스를 중지합니다.

### IntelliJ에서 디버깅

- **준비된 Windows PC**에서 [Order IDE.cmd](Order%20IDE.cmd)로 열고 **Order API (IDE) → Shift+F9**를 누릅니다. [실행 구성](.run/Order%20API%20%28IDE%29.run.xml)이 메인 모듈의 [OrderApplication](src/main/java/dev/sandbox/order/OrderApplication.java)을 `local` 프로필로 시작합니다. VS Code에서는 **F5**입니다.
- **새 PC**에는 IDE와 JDK, 전용 DB·Redis 연결 정보, 키가 포함되지 않습니다. [IDE 최초 준비](docs/ide.md)에 따라 JDK 25와 [외부 설정 예시](docs/application-local.example.yml)를 준비하고 저장소 루트를 Gradle 프로젝트로 엽니다. `.local/config/application-local.yml`과 `.local/keys/`는 Git에서 제외됩니다.
- 두 방식 모두 기본 포트는 `18081`입니다. Compose의 API가 실행 중이면 먼저 중지하세요.

### Swagger에서 첫 결제

1. [헬스](http://127.0.0.1:18081/actuator/health)가 `UP`이면 [Swagger UI](http://127.0.0.1:18081/swagger-ui/index.html)에서 `POST /api/v1/sessions`를 엽니다.
2. 구매자는 `buyer@example.test`, 상품을 등록할 관리자는 `admin@example.test`로 로그인합니다. [IDE로 실행](docs/ide.md)했다면 프로젝트의 `.local/keys/demo.password`에서, Compose로 실행했다면 `docker compose exec -T api cat /run/order/demo.password`로 데모 암호를 확인합니다. 화면이나 로그를 공유할 때 자격 증명을 가려 주세요.
3. **Authorize**에 `accessToken` 값만 넣습니다. `GET /api/v1/products`에서 재고가 있는 상품의 `id`와 `stock`을 기록합니다.
4. `POST /api/v1/orders`의 `Idempotency-Key` 헤더에 새 UUID를 입력합니다. 아래 `productId`를 실제 상품 ID로 바꿔 전송하면 `201 PAID`가 반환됩니다.

   ```json
   {
     "productId": "00000000-0000-4000-8000-000000000001",
     "quantity": 1,
     "autoPay": true,
     "scenario": "SUCCESS"
   }
   ```

5. **같은 키와 본문**으로 한 번 더 보내면 `200`과 같은 주문 ID를 받습니다. `GET /api/v1/orders/{id}`로 주문을 조회하고, 상품 재고가 한 개만 줄었는지 확인합니다.
6. `POST /api/v1/orders/{id}/refunds`를 본문 없이 호출합니다. `REFUNDED`와 복원된 재고를 확인한 뒤 `DELETE /api/v1/sessions/current`로 로그아웃합니다.

Compose에서 새 키로 `scenario`를 `DECLINE`으로 바꾸면 확정 거절과 재고 복원을, `TIMEOUT_AFTER_COMMIT`으로 바꾸면 원장 기록 뒤 응답이 유실된 경우의 재시도를 확인할 수 있습니다. [예약·결제·환불별 결과](docs/api.md#결제와-환불)

## 자동 검증

JDK 25를 `JAVA_HOME`과 `PATH`에 지정한 뒤 전용 테스트 환경에서 실행합니다. Windows에서는 `sh gradlew` 대신 `.\gradlew.bat`를 사용합니다.

```sh
docker compose -f compose.test.yaml up -d --wait
sh gradlew clean build
docker compose -f compose.test.yaml down
```

- `test`는 단위·ArchUnit 검사, `integrationTest`는 실제 PostgreSQL·Redis를 사용하는 통합 검사입니다. `build`가 두 작업과 Spotless, Checkstyle, JaCoCo 기준 검사를 실행합니다. [테스트와 OpenAPI 계약 검사](docs/testing.md) · [버전 선택 이유](docs/adr/0003-gradle.md)
- [ApiIT.stockContention](src/test/java/dev/sandbox/order/ApiIT.java)은 작업 스레드 64개로 재고 100개에 주문 1,000건을 보냅니다. 두 잠금 전략에서 각각 **승인 100건, 품절 900건, 잔여 재고 0개, 승인 원장에 기록된 주문 100개**를 검증합니다. [별도 k6 실험과 한계](docs/performance.md)

## Elastic APM

기본 설정은 비활성화입니다. Compose에서는 `.env`에 `ELASTIC_APM_ENABLED=true`와 OTLP/HTTP 수집 서버의 기본 URL인 `ELASTIC_APM_SERVER_URL`을 지정하고 다시 시작합니다. 응답 헤더 `X-Trace-Id`로 구조화 로그와 Kibana에서 HTTP 요청, JDBC 쿼리와 모의 결제 호출을 추적합니다. [수집 설정·지표·민감정보 제외 검증](docs/apm.md)

[상태 전이](docs/architecture.md) · [API 명세](docs/conventions.md) · [인증](docs/security.md) · [문제 해결](docs/troubleshooting.md) · [기여 방법](CONTRIBUTING.md)
