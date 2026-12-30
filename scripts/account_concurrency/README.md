# 계좌명 변경·체결 경합 MySQL 회귀 검증 (#2/#3)

`AccountRenameConcurrencyMySqlTests`는 별도 생성한 일회용 MySQL 8.0의 `stockspoon_lab` 데이터베이스에서 실행한다. H2 MySQL 모드로 대체하지 않는다. 기본 테스트 실행에서는 환경변수가 없어 이 클래스가 건너뛰어진다. 실제 실행 결과의 tests/skipped를 확인한다.

## 환경

- Java 21, 프로젝트 Gradle wrapper 9.7.1
- MySQL 8.0.46, 기본 REPEATABLE-READ, performance_schema 활성화
- 새 컨테이너/볼륨, localhost 임의 포트. 기존 QA/공유/운영 DB 연결 금지
- DB 스키마는 테스트의 create-drop으로 생성/삭제하며 데이터/볼륨은 종료 후 정리
- 루트 비밀번호는 출력하거나 커밋하지 않고 환경변수로 전달

실행 환경변수는 `STOCKSPOON_MYSQL_URL=jdbc:mysql://127.0.0.1:<임의포트>/stockspoon_lab?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC`, `STOCKSPOON_MYSQL_PASSWORD=<일회용 비밀번호>`다. URL이 localhost의 전용 DB 조건에 맞아야 테스트가 활성화된다.

```bash
./gradlew --no-daemon --max-workers=2 test --tests com.stock_spoon.river_be.execution.service.AccountRenameConcurrencyMySqlTests
```

관련 기존 H2 API/경계/롤백 회귀 및 정적 검사:

```bash
./gradlew --no-daemon --max-workers=2 test \
  --tests com.stock_spoon.river_be.execution.service.AccountRenameConcurrencyMySqlTests \
  --tests com.stock_spoon.river_be.account.controller.AccountControllerTests \
  --tests com.stock_spoon.river_be.account.controller.AccountDeletionTests \
  --tests com.stock_spoon.river_be.execution.service.MarketBuyTransactionTests \
  spotbugsMain
```

## 검증 방식과 한계

초기 현금 1,000,000원, 실제 체결 서비스에 100,000원 1주 매수 시세를 주입한다. 이름 변경이 계좌를 읽은 뒤 이름 중복 검사 경계에서 latch로 대기한다. 다른 스레드에서 체결을 실행하고, 체결 커밋 또는 performance_schema의 계좌 행 잠금 대기가 실제 관측된 뒤 이름 변경을 재개한다.

이름 중복 조회의 반환은 존재하지 않는 테스트 이름에 대해 false로 고정해 실행 순서만 제어한다. 사용자/계좌 조회, INSERT/UPDATE, 트랜잭션 커밋과 행 잠금은 실제 Spring/JPA/MySQL이다. 시세 시간/호가는 고정 대역이다. 실 금융 API·SQS/Redis·운영 장애 재현이나 실제 MySQL HTTP 전체 경로 검증이 아니다.

회귀 테스트는 이름·현금 900,000원·보유 1주·체결 1건을 확인한다. 변경 전 경합 3회 모두 현금이 1,000,000원으로 되돌아와 실패했고 변경 후 3회 모두 잠금 대기와 정상 현금이 확인됐다. 정상 이름 변경도 별도 실행한다. PR 게시 리뷰에서 기존의 없는 사용자 거절 검사를 실제 존재하는 다른 사용자에 대한 ACCOUNT_NOT_FOUND 검사로 보강했다. 실제 HTTP 소유권·활성 상태·중복 이름 등은 기존 H2 테스트와 구분한다.

원본 운영 DB·스키마/AI 계약 변경 없음. 결과는 로컬 검증이며 commit/push/PR·CI·운영 배포 상태와 구분한다. 위키는 별도 요청 전 수정하지 않는다.

PR의 Account MySQL Concurrency workflow는 일회용 MySQL service에서 테스트 4개·건너뜀 0과 경합 3회의 실제 잠금/잔액을 검사한다. 기존 Dev CI의 기본 H2 빌드와 별개이며 배포/이미지 발행을 실행하지 않는다. CI 비밀번호는 해당 일회용 DB에만 쓰는 테스트 값이고 운영 자격증명을 사용하지 않는다.
