# 변경 절차

1. 이슈의 기대 상태와 실패 조건을 정의한다. 결제나 재고 변경에는 재전송·경합·보상 시나리오가 필요하다.
2. [코딩·API·DB 규칙](docs/conventions.md)에 따라 포트, 도메인, 어댑터를 필요한 만큼 수정한다. DB 변경은 새 Flyway 파일로 작성한다.
3. JDK 25에서 `sh gradlew spotlessApply`와 `sh gradlew test`를 실행한다. [전용 테스트 환경](docs/testing.md)을 시작하고 `sh gradlew clean build`로 검증한다. Windows에서는 `.\gradlew.bat`를 사용한다.
4. 경합이나 인덱스가 바뀌면 [부하 및 실행 계획 검증](docs/performance.md)을 반복한다. 수치는 환경·부하·예외와 함께 남긴다.
5. `git diff --check`와 변경 목록을 확인한다. 비밀, 개인 메모, 테스트 데이터, 생성 결과물을 제외한다. 커밋은 `feat: 승인 실패 시 재고 복원`처럼 Conventional Commits 유형과 한국어 설명을 사용한다.

설계 선택이 바뀌면 `docs/adr`에 결정 배경, 검토한 대안, 비용, 검증 근거를 남긴다. 변경 설명에는 재현 명령과 검증 범위를 포함한다.

## 커밋 메시지

`init`, `feat`, `fix`, `chore`, `docs` 중 하나를 고르고 변경 내용을 한글로 짧게 적는다. 예시는 `docs: 실행 방법 정리`다.
