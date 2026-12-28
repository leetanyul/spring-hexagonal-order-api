# 실행 설정과 문제 해결

## 환경 분리

Compose 기본 프로젝트는 `spring-hexagonal-order-api`다. 네트워크와 볼륨은 프로젝트 단위로 분리한다. 개발 DB 이름은 `sandbox_order`, Redis 기본 접두사는 `order:`다. PostgreSQL과 Redis 포트는 개발 Compose에서 호스트에 공개하지 않는다. 테스트용 스택은 [검증 절차](testing.md)를 참조한다.

공용 데이터와 분리된 별도 인프라에 연결할 때는 [환경변수 예시](../.env.example)를 참고해 셸 또는 비밀 관리 도구로 값을 주입하고 JAR를 실행한다. JAR는 `.env`를 자동으로 읽지 않는다. 데모 시드와 장애 주입은 독립 실행 시 기본으로 꺼진다.

```sh
./mvnw -B -ntp package -DskipTests
java -jar target/orders.jar
```

`DB_URL`에는 PostgreSQL JDBC URL을, `DB_USER`와 `DB_PASSWORD`에는 해당 전용 DB 계정을 넣는다. Flyway가 시작할 때 테이블과 인덱스를 만들 수 있어야 한다. `REDIS_HOST`, `REDIS_PORT`, `REDIS_PASSWORD`, `REDIS_PREFIX`를 별도로 지정한다. `JWT_SECRET`에는 최소 32바이트의 충분히 무작위인 비밀을 주입한다. 네트워크 노출이 필요 없으면 `SERVER_ADDRESS=127.0.0.1`로 설정한다. 개발 전용 시드가 필요하면 새 전용 DB에서 `DEMO_ENABLED=true`와 12~128자 `DEMO_PASSWORD`를 제공한다.

| 증상 | 확인 및 조치 |
|---|---|
| API가 시작되지 않음 | `docker compose ps -a`로 init 종료 코드 0, DB와 Redis의 healthy 상태를 확인한다. 앱 로그에서 Flyway와 서명 키 설정을 확인한다. |
| 호스트 포트 충돌 | `.env`의 API_PORT를 변경하고 Compose를 다시 실행한다. 테스트용 포트는 TEST_PG_PORT, TEST_REDIS_PORT를 사용한다. |
| 비밀번호가 맞지 않음 | 처음 생성한 DB와 키 볼륨을 한 세트로 유지한다. 데모 계정은 초기 생성 시에만 비밀번호를 저장한다. 수동으로 기존 키 볼륨을 삭제하지 않는다. |
| 401 또는 429 | 갱신 토큰을 접근 토큰으로 보내지 않았는지 확인한다. 갱신 재사용이나 로그아웃 후에는 다시 로그인한다. 실패 제한 만료까지 최대 5분 기다린다. |
| 409 응답 | OUT_OF_STOCK은 재고를, IDEMPOTENCY_CONFLICT는 같은 키에 해당하는 기존 요청의 본문을 확인한다. |
| 결제 대기 지속 | 주문 ID로 조회하고 PG 원장과 DB 연결을 확인한다. 동일 요청 키로 재시도한다. 임의로 재고를 더하지 않는다. |
| 503 응답 | Redis와 DB 상태, 풀 여유, 로그인 폭주를 확인한다. traceId로 같은 요청의 로그를 찾는다. |
| k6 연결 실패 | 호스트의 파일 디스크립터와 소켓 한도, 프록시, CPU, VU별 사전 연결 성공 여부를 확인한다. 주문 수만으로 성공을 판정하지 않는다. |

이미 실행 중인 전용 환경을 종료할 때 `docker compose down`을 사용한다. 데모 데이터를 처음부터 다시 만들려면 기존 스택을 보존한 채 다른 Compose 프로젝트명과 다른 API_PORT를 지정할 수 있다.
