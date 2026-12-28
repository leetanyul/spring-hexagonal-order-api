# ADR 0003 · Java 25에서 Gradle Wrapper와 Spring Boot 4.0 사용

결정 상태는 채택이다.

[지원 범위와 버전](../testing.md#테스트-환경)을 함께 맞추기 위해 Java 25를 실행할 수 있는 Gradle 9과 이를 지원하는 Spring Boot 4.0을 선택했다. Gradle 8로 유지하면 빌드 JVM과 애플리케이션의 JDK가 갈린다. Wrapper는 배포본 해시를 검증하고 CI가 Wrapper JAR을 별도로 확인한다. 데몬, 도구 체인과 컴파일 타깃은 25다. 패치 버전을 올릴 때는 Windows 실행 스크립트의 버전 검사, CI의 Linux 아카이브 해시, Docker의 빌드·런타임 이미지 다이제스트를 함께 갱신한다.

Boot가 관리하는 Jackson 3과 JUnit 플랫폼을 사용한다. 숫자 열거형과 잘못된 입력 거부, 기존 HTTP 422 문구와 OpenAPI 계약을 회귀 검사한다. 단위 검사와 통합 검사를 분리하되 `check`에서 통과 수와 커버리지를 합산 검증해 `*IT` 누락을 막는다. [IDE 실행 구성](../ide.md)도 배포 JAR과 같은 메인 모듈의 `OrderApplication`을 실행하고 `local` 프로필로 외부 설정을 읽는다. 테스트 서비스와 개발용 서비스는 같은 데이터를 사용하지 않는다.
