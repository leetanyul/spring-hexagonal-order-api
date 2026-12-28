# 검증 절차

## 테스트 환경

Java 17과 Docker Compose v2가 필요하다. 테스트용 PostgreSQL과 Redis는 기본 개발 환경과 네트워크·프로젝트 이름·저장소가 다르다. 호스트에는 루프백 포트 25481, 26381만 연다. 테스트용 DB는 임시 저장소와 신뢰 인증을 사용한다. 실제 데이터나 공용 DB를 연결하지 않는다.

```sh
docker compose -f compose.test.yaml up -d --wait
./mvnw -B -ntp clean verify
STOCK_MODE=OPTIMISTIC ./mvnw -B -ntp clean verify
docker compose -f compose.test.yaml down
```

Windows PowerShell에서는 `.\mvnw.cmd -B -ntp clean verify`를 사용한다. 전략 변경은 `$env:STOCK_MODE = 'OPTIMISTIC'`을 실행한 다음 검증한다. 기본값 복귀는 `$env:STOCK_MODE = 'PESSIMISTIC'`이다. 단위 검사만 빠르게 볼 때는 `./mvnw test`를 실행한다.

Docker 없이도 루프백의 격리된 PostgreSQL 16에 `sandbox_order_test` DB와 전용 계정을 준비하고 Redis를 실행하면 검증할 수 있다. `TEST_PG_PORT`, `TEST_DB_USER`, `TEST_DB_PASSWORD`, `TEST_REDIS_PORT`로 변경한다. 통합 테스트는 무작위 HTTP 포트와 실행마다 다른 Redis 키 접두사를 사용한다. DB에 매번 새 테스트 데이터가 생긴다.

## 검사 범위

| 대상 | 수 | 주요 검증 |
|---|---:|---|
| OrderTest | 8 | 정수 금액, 수량 경계, 멱등 충돌, 늦은 응답 및 상태 전이 |
| SignedTokensTest | 7 | 서명 키, 알고리즘, 발급자, 대상, 만료와 누락, 목적 검사 |
| ArchitectureTest | 4 | 도메인·유스케이스 독립성, 웹·영속성·인증 어댑터 의존 방향 |
| ApiIT | 20 | 실제 HTTP와 PostgreSQL·Redis, 접근 통제, 동시 세션 회전, 재고 경합, 중복 결제·환불, 승인과 취소 경합, 오류 보상·복구 |

Spotless와 Checkstyle은 verify 단계에서 실행한다. 결과는 `target/surefire-reports`, `target/failsafe-reports`, `target/site/jacoco/index.html`에서 확인한다. 두 모드 사이 `clean`으로 이전 실행 기록을 비운다. 추가로 [k6 재현](performance.md)에서 1,000건을 검증한다.

최종 검증에서 기본 비관적 잠금과 낙관적 갱신 모두 각각 39건 통과, 실패·오류·건너뜀 0건이었다. 두 실행의 JaCoCo 집계는 각각 라인 531/563(94.32%), 분기 141/176(80.11%)였다. Checkstyle 위반도 0건이었다.

## 장애를 직접 확인하기

기본 Compose에는 `MOCK_FAILURES=true`가 적용된다. 아래 표의 값을 `POST /api/v1/orders`의 `scenario`로 지정한다. 각 경우 새 키와 재고가 있는 상품이 필요하다.

| 값 | 동작 |
|---|---|
| SUCCESS | 승인 후 PAID |
| DECLINE | 확정 거절 후 재고 복원과 422 |
| SLOW | 게이트웨이 응답을 250 ms 늦춘다. 이때 DB 잠금을 놓는다. |
| RETRY_ONCE | 첫 호출을 불명으로 처리한 뒤 두 번째에 승인한다. |
| TIMEOUT_AFTER_COMMIT | PG 원장 커밋 직후 응답을 유실하고 같은 작업 키로 결과를 읽는다. |

두 차례 모두 응답이 유실되는 경우는 통합 테스트에서 별도 게이트웨이 구현으로 주입한다. 승인과 환불 모두 진행 중인 주문을 다시 찾아 한 번만 반영하는지 검증한다.

격리된 로컬 Redis에만 `CLIENT PAUSE 3500 ALL`을 적용하고 직후 토큰을 넣어 상품을 조회했다. 평상시 200, 2초 제한을 넘기면 503 UNAVAILABLE, 복구 후 같은 토큰으로 200을 받았다. 모의 장애를 끈 JAR에서는 DECLINE 요청이 400 INVALID_INPUT으로 거부됐다. 로그인 정보와 토큰이 구조화 로그에 그대로 남는지도 확인했다.

## 자동화

[GitHub Actions](../.github/workflows/ci.yml)는 새 러너에서 PostgreSQL과 Redis 서비스를 준비하고 Maven 검증 및 커버리지 업로드, Compose 빌드와 health·OpenAPI 점검을 실행하도록 구성했다. 이 저장소에서는 로컬 Maven 검증과 Compose v2.39.4의 두 구성 파일 해석을 실행했다. Docker 엔진과 원격 저장소가 없어 컨테이너 실행과 GitHub Actions 자체는 확인하지 않았다.
