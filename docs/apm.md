# Elastic APM에서 주문 한 건 따라가기

## 로컬 JVM과 Docker

Java 25와 Spring Boot 4.0의 실행 JAR에 [OpenTelemetry Java SDK](https://opentelemetry.io/docs/languages/java/sdk/)와 OTLP/HTTP Protobuf 전송기를 포함한다. [Elastic APM Server 8.15](https://www.elastic.co/guide/en/observability/8.15/apm-open-telemetry-direct.html)가 받는 `/v1/traces` 경로를 SDK 설정에서 붙인다. 같은 JVM에 Java 에이전트나 자동 계측 스타터를 추가하면 수집이 중복될 수 있다.

| 환경변수 | 기본값과 의미 |
|---|---|
| ELASTIC_APM_ENABLED | `false`. true일 때만 전송기를 생성하고 JDBC 계측을 연결한다. |
| ELASTIC_APM_SERVER_URL | 기본값 없음. 프로토콜과 호스트, 필요하면 포트를 포함한다. 경로, 사용자 정보, 쿼리 문자열은 허용하지 않는다. |
| ELASTIC_APM_SERVICE_NAME | `spring-hexagonal-order-api` |
| ELASTIC_APM_ENVIRONMENT | `local` |
| ELASTIC_APM_SERVICE_VERSION | `1.0.0`. 검증할 빌드에 맞춰 지정한다. |
| ELASTIC_APM_TRANSACTION_SAMPLE_RATE | `1.0`. 0~1 사이 비율로 HTTP 요청 단위에서 결정한다. |
| ELASTIC_APM_SECRET_TOKEN, ELASTIC_APM_API_KEY | 기본값 없음. 인증이 필요할 때 한 가지만 비밀 환경변수로 주입한다. |

**Docker**에서는 `.env.example`을 `.env`로 복사한다. 아래 예시의 주소를 컨테이너에서 도달 가능한 APM Server로 바꾼 뒤 `docker compose up -d --build --wait`를 실행한다. 컨테이너의 127.0.0.1은 컨테이너 자신이다. 공개 저장소에 실제 주소나 인증 값을 넣지 않는다. 자격 증명은 HTTPS에서 사용한다. 테스트용 숫자 루프백 주소에만 평문 인증을 허용한다.

```dotenv
ELASTIC_APM_ENABLED=true
ELASTIC_APM_SERVER_URL=https://apm.example.invalid:8200
ELASTIC_APM_ENVIRONMENT=local
ELASTIC_APM_TRANSACTION_SAMPLE_RATE=1.0
```

**독립 JAR**는 [DB·Redis·JWT 설정](troubleshooting.md)을 먼저 준비한다. JAR가 `.env`를 자동으로 읽지 않으므로 같은 값을 셸에 지정한다. Windows PowerShell 예시는 다음과 같다.

```powershell
.\gradlew.bat bootJar
$env:ELASTIC_APM_ENABLED = 'true'
$env:ELASTIC_APM_SERVER_URL = 'https://apm.example.invalid:8200'
java -jar build/libs/orders.jar
```

끄려면 `ELASTIC_APM_ENABLED=false`로 바꾸고 JVM을 다시 시작하거나 Compose 서비스를 다시 생성한다. 주소나 샘플링 설정을 사용할 수 없으면 값을 노출하지 않는 경고를 남기고 전송을 끈다. 수집기 장애 시 최대 2,048개 스팬을 비동기 큐에 쌓는다. 전송 실패나 큐 포화로 추적이 누락될 수 있다. 주문 요청은 전송 완료를 기다리지 않는다.

## 추적 찾기

1. [README의 첫 결제](../README.md#swagger에서-첫-결제)대로 로그인하고 새 UUID로 `POST /api/v1/orders`를 호출한다. Swagger의 응답 헤더에서 `X-Trace-Id`를 복사한다. 문제 응답의 `traceId` 및 구조화 로그의 `trace.id`와 같은 값이다. 클라이언트가 보낸 임의의 식별자를 사용하지 않는다.
2. Kibana의 APM 서비스 목록에서 서비스와 환경 `local`, 요청 시각 범위를 선택한다. Transactions에서 `POST /api/v1/orders`의 처리량과 지연을 확인한다. Discover에서 `traces-apm*` 데이터 보기로 `service.name : "spring-hexagonal-order-api" and trace.id : "<복사한 값>"`을 검색한다. 예외 이벤트는 `logs-apm.error*`에서 같은 ID로 조회한다.
3. DB 소요시간은 `span.type : "db"`, 모의 PG 시도는 `span.name : "mock-pg CHARGE"`로 좁힌다. PG 스팬은 프로세스 안에서 외부 결제 계약을 모의하는 CLIENT 스팬이다. 하위 원장 SQL 시간이 포함되므로 단순 합산하면 중복된다. 실제 결제망 왕복 시간은 측정하지 않는다.

| 요청 | 확인할 기록 |
|---|---|
| SUCCESS | `UPDATE products reserve`, `INSERT orders`, 모의 승인과 하위 `INSERT payments`, `UPDATE orders`, PAID |
| DECLINE | HTTP 422와 DECLINED, `UPDATE products release`. 예상된 업무 거절로 서버 예외를 생성하지 않는다. |
| TIMEOUT_AFTER_COMMIT | 같은 주문의 PG 시도가 UNKNOWN과 SUCCESS 두 건이다. 재시도 SQL 실행 수와 원장에 커밋된 건수는 다를 수 있다. |
| 서버 장애 | HTTP 5xx와 failure, 예외 유형. 인증 필터에서 종료되어 MVC 경로를 모르는 요청은 `unmatched`로 묶는다. |

## 수집 범위와 검증

서버가 요청마다 새 trace를 시작한다. HTTP 메서드·라우트 템플릿·상태, 주문 상태, PG 작업·시도·결과, 정해진 JDBC 작업명과 소요시간을 수집한다. 요청 URL, 헤더, 쿠키, 본문, SQL 원문과 값, 예외 원문과 스택은 스팬에 담지 않는다. 구조화 로그는 표준 출력으로 내보낸다. 별도 로그 적재 설정이 있어야 Kibana에서 로그도 조회할 수 있다. 샘플링이 1 미만이면 로그에 ID가 있어도 추적이 없을 수 있으며, 표시되는 처리량은 수집 표본의 영향을 받는다.

[테스트 전용 PostgreSQL·Redis](testing.md)를 실행하고 `sh gradlew clean build`를 사용한다. `ApiIT`는 계측을 끄고 기존 주문과 권한 규칙을 확인한다. `ApmIT`는 루프백 수집기에서 실제 Protobuf를 해석해 부모·자식 관계, 중복 여부, 승인·거절·응답 유실, 500·503, 수집기 중단, 민감 정보 제외를 검증한다. 테스트는 공용 APM에 전송하지 않는다.

### 개발 환경에서 확인한 결과

격리된 DB와 Redis로 JAR를 실행해 합성 데이터를 보냈다. Kibana 8.15.3에서 서비스명과 직접 발급받은 trace ID로 범위를 좁혀 조회했다. 승인·거절·재시도·상세 조회·Redis 지연 요청 5건의 ID가 구조화 로그와 모두 일치했다.

- 정상 승인은 요청 한 건에 DB 스팬 8개와 `external / mock` 스팬 1개가 연결됐다. 결제 원장 INSERT는 PG 스팬 아래에 있었다.
- 거절은 422와 DECLINED로 기록됐고 예외가 없었다. 승인 응답을 한 번 유실한 경우 PG 스팬 2개와 최종 PAID를 확인했다.
- 테스트 전용 Redis 응답을 늦추자 503과 QueryTimeoutException 오류 1건이 기록됐다. 복구 후 같은 토큰으로 다시 200을 받았다.
- 이 표본에서 쿼리, 본문, 인증 헤더, 쿠키, 사용자 이름·이메일, SQL 원문 필드는 없었다. APM Server가 생성한 `url.full`에는 프로토콜 표기만 있었다.

## 주문 지표 조회

트레이스와 같은 OTLP/HTTP 수집 주소에서 `/v1/metrics`로 5초마다 집계값을 내보낸다. 인증과 비활성화 설정은 트레이스와 같다. 지표는 트레이스 표본율과 무관하다. 주문별 ID, 이메일, URL, 토큰은 지표 차원으로 쓰지 않는다.

| 이름 | 종류와 라벨 | 조회 방법 |
|---|---|---|
| `orders.stock` | 누적 카운터, `labels.outcome` | 기간 내 SOLD_OUT 증가량을 RESERVED와 SOLD_OUT 증가량의 합으로 나눈다. 신규 예약 커밋만 분모에 넣으며 재전송은 제외한다. CONFLICT 증가량은 재고 버전 충돌 횟수다. |
| `orders.payment.duration` | 델타 히스토그램, `labels.operation` | CHARGE·REFUND별 PG 시도 지연(ms)의 p95를 본다. 재시도도 각각 측정한다. |
| `orders.recovery.due` | 게이지 | 스케줄 실행 직전 복구 시각이 지난 건수다. 같은 DB를 보는 인스턴스가 여러 개면 최신값의 최댓값을 본다. |
| `orders.recovery.failures` | 누적 카운터, `labels.stage` | CLAIM, RECOVERY, RESCHEDULE, EXPIRY, MANUAL 단계별 증가량을 본다. 한 건의 실패에서 복수 단계가 기록될 수 있다. |

Kibana Discover의 `metrics-apm.app.*`에서 `service.name:"spring-hexagonal-order-api" and service.environment:"local"`로 거른 뒤 지표 이름으로 필터링한다. 누적 카운터는 인스턴스별 재시작을 고려해 증가량으로 바꾼 뒤 합산한다. 분모가 0인 구간은 비워 둔다.

격리된 Elastic APM Server 8.15.3의 파일 출력에서 `data_stream.dataset`이 `apm.app.spring_hexagonal_order_api`인지, `metricset.name`이 `app`인지 확인하고 `metricset.samples[].name`으로 네 지표를 조회했다. JDK 25 전환 후 JDI 디버그 실행에서 주문 생성 201의 DB 스팬은 9개, 모의 PG 스팬은 1개였다. 같은 요청의 재전송 200은 각각 2개와 0개였다. HTTP 실행에서 재고·결제 지연·대기 건수 지표를 확인했고 별도의 고정 입력으로 실패 단계와 충돌 라벨도 확인했다. 이 버전에서 누적 히스토그램이 누락돼 [Elastic의 집계 방식 안내](https://www.elastic.co/docs/reference/opentelemetry/compatibility/limitations)에 따라 히스토그램만 델타로 바꿨다. 구간 대표값이므로 원래의 단건 시간과 다를 수 있다. 공용 Elasticsearch·Kibana에 신규 지표를 적재하거나 조회하지 않았다.
