# 검증 절차

## 테스트 환경

[Gradle 호환성 표](https://docs.gradle.org/current/userguide/compatibility.html)에 따르면 JDK 25로 Gradle을 실행하려면 9.1 이상이 필요하다. [Spring Boot 3.5 플러그인](https://docs.spring.io/spring-boot/3.5/gradle-plugin/introduction.html)은 Gradle 7·8을 지원한다. [4.0 플러그인](https://docs.spring.io/spring-boot/4.0/gradle-plugin/introduction.html)으로 옮겨 Gradle 9.9.4와 Boot 4.0.11을 사용한다. [springdoc 호환표](https://springdoc.org/index.html)에 따라 3.0 계열을 사용한다.

JDK 25(검증 버전 Temurin 25.0.5.1+2)를 현재 셸의 `JAVA_HOME`과 `PATH`에 지정한다. Windows에서는 [최초 준비](ide.md) 후 `$env:JAVA_HOME = (Resolve-Path .local/jdk25).Path`로 지정하면 Wrapper가 그 JDK를 사용한다. `sh gradlew --version`으로 실행 JVM과 데몬을 확인한다. Wrapper가 배포본 SHA-256을 검증한다. Java 도구 체인, 컴파일 타깃, 테스트 JVM은 모두 25다. `sh gradlew bootJar`로 만드는 `build/libs/orders.jar`도 Java 25로 실행한다.

아래 예시는 Docker Compose v2를 사용한다. 테스트용 PostgreSQL과 Redis는 기본 개발 환경과 네트워크·프로젝트 이름·저장소가 다르다. 호스트에는 루프백 포트 25481, 26381만 연다. 테스트용 DB는 임시 저장소와 신뢰 인증을 사용한다. 실제 데이터나 공용 DB를 연결하지 않는다.

```sh
docker compose -f compose.test.yaml up -d --wait
sh gradlew clean build
STOCK_MODE=OPTIMISTIC sh gradlew clean build
docker compose -f compose.test.yaml down
```

Windows PowerShell에서는 `.\gradlew.bat clean build`를 사용한다. 전략 변경은 `$env:STOCK_MODE = 'OPTIMISTIC'`을 실행한 다음 검증한다. 기본값 복귀는 `$env:STOCK_MODE = 'PESSIMISTIC'`이다. 단위 검사만 빠르게 볼 때는 `sh gradlew test`를 실행한다.

Docker 없이도 루프백의 격리된 PostgreSQL 16에 `sandbox_order_test` DB와 전용 계정을 준비하고 Redis를 실행하면 검증할 수 있다. `TEST_PG_PORT`, `TEST_DB_USER`, `TEST_DB_PASSWORD`, `TEST_REDIS_PORT`로 변경한다. 통합 테스트는 무작위 HTTP 포트와 실행마다 다른 Redis 키 접두사를 사용한다. DB에 매번 새 테스트 데이터가 생긴다.

## 검사 범위

| 대상 | 수 | 주요 검증 |
|---|---:|---|
| OrderTest | 8 | 정수 금액, 수량 경계, 멱등 충돌, 늦은 응답 및 상태 전이 |
| SignedTokensTest | 7 | 서명 키, 알고리즘, 발급자, 대상, 만료와 누락, 목적 검사 |
| ArchitectureTest | 4 | 도메인·유스케이스 독립성, 웹·영속성·인증 어댑터 의존 방향 |
| OrderTracingTest | 10 | 기본 비활성화, 샘플링 0, 잘못된 비율·주소·인증 조합 처리 |
| ApmIT | 6 | 로컬 OTLP 수집기로 HTTP·JDBC·모의 결제 스팬, 응답 유실, 오류·정보 보호, 수집기 중단 검증 |
| ApiIT | 20 | 실제 HTTP와 PostgreSQL·Redis, 접근 통제, 동시 세션 회전, 재고 경합, 중복 결제·환불, 승인과 취소 경합, 오류 보상·복구 |

Gradle `build`는 `check`를 통해 Spotless, Checkstyle, 단위·ArchUnit(`test`), HTTP·DB·OTLP(`integrationTest`), 두 작업의 JaCoCo 합산 보고서와 하한을 검사한다. `verifyTestCounts`는 각각 35건, 39건 미만 통과 시 실패한다. `*IT`는 매번 새로 실행한다. 결과는 `build/test-results/test`, `build/test-results/integrationTest`, `build/reports/jacoco/test/html/index.html`에서 확인한다. 두 모드 사이 `clean`으로 이전 실행 기록을 비운다. 추가로 [k6 재현](performance.md)에서 1,000건을 검증한다.

[Elastic APM 계측](apm.md)·예약 만료·복구 개선 후 단위·아키텍처 35건, 통합 39건이 통과했다. 실패·오류·건너뜀과 Checkstyle 위반은 0건이다. 전체 JaCoCo 라인 947/983(96.34%), 분기 356/403(88.34%), 핵심 라인 257/257이었다. 두 주문 중 첫 주문만 세 차례 예외를 내면 변경 전 PG 호출은 3:0, 변경 후 3:1이었다. 새 주문은 실패하는 기존 100건과 함께 첫 주기에 처리됐다.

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

[GitHub Actions](../.github/workflows/ci.yml)는 새 러너에서 PostgreSQL과 Redis 서비스를 준비하고 Gradle 검증 및 커버리지 업로드, Compose 빌드와 health·OpenAPI 점검을 실행하도록 구성했다. 이 저장소에서는 로컬 Gradle 검증과 Compose v2.39.4의 두 구성 파일 해석을 실행했다. 로컬 Docker 엔진이 없어 컨테이너 실행을 확인하지 못했다. 원격 GitHub Actions는 실행하지 않았다.

## 변경 검사

전용 테스트 서비스에서 `sh gradlew clean build` 후 `python3 infra/quality.py --base HEAD`로 작업 트리를 검사한다. Windows는 `.\gradlew.bat`와 `py -3`을 사용한다. CI에서는 PR 기준 SHA 또는 push 직전 SHA를 사용한다. 이전 이력이 없는 첫 push에는 전체 실행 가능 라인을 기준으로 삼는다.

- 자동 테스트는 깨끗한 서비스의 기본 스키마에 전체 Flyway를 적용한다. `ApiIT.schemaUpgradePreservesLiveOrdersAndAssignsGracePeriod`는 별도의 임시 스키마에 V1을 적용하고 예약·승인 중·환불 중·결제 완료 데이터를 넣은 뒤 최신 마이그레이션, 제약, 유예 기간, 재적용을 확인한다. 전용 DB만 사용한다. 반복 실행 시 이 스키마는 테스트 DB와 함께 폐기한다.
- 변경 전 JaCoCo의 전체 라인 94.65%, 분기 81.25%, 도메인·애플리케이션 라인 99.31%, 분기 87.18%를 정수로 내린 값을 하한으로 삼았다. 변경 라인은 전체 라인과 같은 94%, 분기는 기존 전체 분기율을 5% 단위로 내린 80%다. 포트와 새 파일을 포함하며 테스트나 클래스를 제외하지 않는다. 변경 라인에 실행 분기가 없으면 분기 검사는 해당되지 않는다.
- `infra/quality.py`는 IntelliJ와 VS Code의 실행 구성에서 `OrderApplication` 진입점, `local` 프로필, 외부 설정 경로와 인수 파일 사용을 대조한다. IntelliJ의 `main` 모듈, JDK 25와 프로젝트 작업 디렉터리도 확인한다. 실제 창에서 열리는 프로필과 Shift+F9는 [IDE 절차](ide.md)로 검증한다.
- `ApiIT.generatedContractMatchesHttp`가 실제 Swagger JSON을 `build/openapi.json`에 쓴다. 임시 서버 주소를 뺀 경로·스키마·전역 설정을 정렬하고 `config/openapi-contract.json`의 해시와 비교한다. 의도한 변경은 응답과 호환성을 검토하고 `python3 infra/quality.py --write-contract`를 명시적으로 실행한 뒤 변경된 항목을 다시 검토한다.
- Linux x64에서 `bash infra/security.sh`로 작업 트리 비밀정보와 배포 JAR 의존성을 검사한다. 검증된 해시의 [Gitleaks](https://github.com/gitleaks/gitleaks)와 [Trivy](https://trivy.dev/docs/latest/advanced/air-gap/) 실행 파일, 취약점 DB와 Java DB를 내려받고 로컬에서 검사한다. Gitleaks는 값 전체를 가린다. 소스와 JAR을 외부 검사 서비스로 전송하지 않는다. 누락된 의존성 목록이나 새 HIGH·CRITICAL 탐지는 실패다.
- 첫 검사에는 승인된 기준선이 없다. `build/trivy.json`에서 패키지·버전·탐지 ID·심각도를 대조하고 호환되는 패치를 반영한 뒤 남은 항목만 `config/trivy-baseline.txt`에 명시한다. Boot 4.0.11 전환 후 실행 JAR의 패키지 148개에서 HIGH·CRITICAL 탐지가 0건이어서 기존 기준선 7개를 지웠다. 버전 또는 심각도가 바뀌면 다시 실패한다. 새 진단 DB로 정기 재검토하고 해결된 항목은 기준선에서도 지운다.
