# 작업 지침

- 이 저장소는 JDK 25, Gradle Kotlin DSL과 Spring Boot 4.0 기반 주문 API다. 변경 전 [상태 전이](docs/architecture.md)와 [코드 규칙](docs/conventions.md)을 읽는다.
- 도메인의 상태와 불변식을 먼저 검증한다. 저장소·인증·PG 구현은 출력 포트 뒤에 둔다. ArchUnit 규칙을 유지한다.
- 재고와 주문은 같은 트랜잭션으로 반영한다. 외부 호출 구간에서 재고나 주문 행을 잠그지 않는다. 미확정 결제를 확정 거절로 처리하면 안 된다.
- 새 API에 인증과 소유권 테스트를 추가하고 공개 경로는 명시적으로 관리한다. 서명 키, 자격 증명, 개인정보, 토큰을 저장소와 로그에 남기지 않는다.
- 개발 Compose와 테스트 Compose를 구분한다. k6와 장애 주입은 격리된 로컬에 한정한다. 사용자 데이터나 다른 서비스의 프로세스를 정리하지 않는다.
- Gradle Wrapper를 유지한다. `test`는 단위·아키텍처, `integrationTest`는 `*IT`를 실행한다. 전용 DB와 Redis를 준비하고 `clean build` 후 OpenAPI와 커버리지 기준을 확인한다.
- [기여 절차](CONTRIBUTING.md)에 따라 테스트와 빌드를 실행하고 실행하지 못한 항목은 원인을 적는다. 개인 면접 메모는 Git과 이미지에 넣지 않는다.
