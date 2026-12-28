# Windows에서 주문 API 디버깅

## 준비된 PC에서 실행

1. [Order IDE.cmd](../Order%20IDE.cmd)를 더블클릭한다. 이 실행 파일은 프로젝트 전용 IntelliJ IDEA와 Gradle 홈을 선택한다. 이미 해당 프로젝트가 열려 있으면 이 단계는 건너뛴다.
2. 기본 **Order API (IDE)** 구성에서 **Shift+F9**를 누른다. VS Code의 [Java 구성](../.vscode/launch.json)은 **F5**를 쓴다.
3. [헬스](http://127.0.0.1:18081/actuator/health)가 `UP`이면 [Swagger UI](http://127.0.0.1:18081/swagger-ui/index.html)를 연다. [데모 계정](../README.md#swagger에서-첫-결제)과 로컬 `.local/keys/demo.password`의 암호로 로그인하고 `accessToken` 값만 **Authorize**에 입력한다.
4. 상품 목록에서 재고가 있는 상품을 고른 뒤 UUID 형식의 `Idempotency-Key`로 주문을 만든다. [OrderService.place](../src/main/java/dev/sandbox/order/application/OrderService.java)의 `placement =`에서 멈추면 **F9**로 재개한다. 같은 주문을 재전송하면 201에 이어 200이 오고 주문 ID는 동일하다.
5. **Ctrl+F2**는 앱만 중지한다. Gradle로 시작한 앱을 직접 중지한 직후에는 콘솔에 `Build cancelled`와 `BUILD FAILED`가 표시될 수 있다. 컴파일 결과는 Build 창에서 확인한다.

## 실행 구성

[공유 Application 구성](../.run/Order%20API%20%28IDE%29.run.xml)은 Gradle의 `spring-hexagonal-order-api.main` 모듈에서 [OrderApplication](../src/main/java/dev/sandbox/order/OrderApplication.java)을 직접 시작한다. Spring Boot 플러그인이 없어도 된다. 앱 시작 시 별도 준비 스크립트나 로컬 DB 프로세스를 실행하지 않는다.

| 항목 | 값 |
|---|---|
| 프로젝트와 작업 디렉터리 | [settings.gradle.kts](../settings.gradle.kts)가 있는 저장소 루트 |
| Project SDK, Gradle JVM, 실행 JDK | Temurin 25.0.5.1+2 |
| 빌드 | Gradle Wrapper |
| Shorten command line | `@argfile` |
| SPRING_PROFILES_ACTIVE | `local` |
| SPRING_CONFIG_ADDITIONAL_LOCATION | `file:./.local/config/application-local.yml` |

## 새 PC 최초 준비

- [Java 25 지원](https://www.jetbrains.com/help/idea/supported-java-versions.html)과 Gradle 9 동기화가 가능한 IntelliJ IDEA를 사용한다. Temurin JDK를 `.local/jdk25`에 설치하고 프로젝트 루트를 Gradle로 연다. 이 PC의 실행 파일은 `.local/idea25`에 풀어 둔 IntelliJ IDEA 2026.3.2와 전용 설정을 사용한다. 일반 설치본에서 프로젝트 루트를 직접 열 수도 있다.
- [외부 설정 예시](application-local.example.yml)를 `.local/config/application-local.yml`로 복사하고 자리표시자를 해당 설치 전용 값으로 채운다. 예시를 그대로 환경변수 참조로 써도 된다. DB URL 두 곳은 같은 전용 DB를 지정한다. Flyway 역할만 스키마에 객체를 만들 수 있어야 한다. 앱 역할에는 `users`, `payments` 조회·삽입과 `products`, `orders` 조회·삽입·변경 권한이 필요하다. 새로운 DB는 [마이그레이션](../src/main/resources/db/migration) 후 해당 권한을 부여한다.
- Redis 비밀번호와 설치별 고유한 `order:` 접두어를 설정한다. 기존 설치는 전용 DB와 접두어를 유지해야 기존 데이터와 세션이 이어진다. 접두어만으로 서버 권한이 제한되지는 않는다.
- `.local/keys/signing.key`와 `.local/keys/demo.password`는 기존 값을 유지한다. 새 환경에서는 각각 충분한 길이의 무작위 값으로 준비한다. JWT 서명 키는 32바이트 이상, 데모 암호는 12~128자다. [APM](apm.md)은 외부 설정의 `orders.apm`에서 선택한다.
- 접속 정보와 키는 Git과 이미지에서 제외한다. 준비된 PC는 사용자 전용 ACL과 Windows EFS로 외부 YAML을 보호한다. 보호된 원본 설정은 앱이 직접 읽지 않는다. 연결 정보가 교체되면 이 외부 설정도 갱신한다. 공용 개발 서버 없이 시연하려면 [Compose](../README.md)를 사용한다. [통합 테스트](testing.md)는 별도 임시 DB와 Redis에서만 실행한다.

## 실행 실패 확인

- 빌드 성공 직후 `CreateProcess error=206`이 나오면 선택한 실행 구성의 **Shorten command line**을 확인한다. 긴 Windows 클래스패스는 JDK 인수 파일로 전달한다. 자동 생성한 Spring Boot 구성으로 전환했으면 위 표의 프로필과 외부 설정 경로도 확인한다.
- Jackson 3이나 Spring Web 7의 클래스가 보이지 않으면 Gradle 창에서 루트 연결과 동기화 결과, `.main` 모듈을 확인한다. 프로젝트 언어 수준과 Gradle JVM을 모두 25로 맞춘다.
- 외부 파일이 없거나 다른 Windows 계정으로 암호화된 경우, 포트가 점유된 경우, DB 접근이 차단된 경우에는 설정 파일·접근 권한과 연결을 확인한다. 비밀값을 실행 인수나 로그에 넣지 않는다.
