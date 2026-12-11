# Sidepick PR #7·#8·#9 결합 검증

기준: 공개 `main` `ed040ead`, PR #7 `70358ba2`, PR #9 `58d434f1`, PR #8 `175f6853`. PR #9 위에 #8의 테스트 계약 수정 커밋을 cherry-pick한 격리 브랜치에서 검증한다. 원래 세 PR과 사용자 dirty worktree는 변경하지 않는다.

## 계약 검토

- PR #8은 런타임 API 구현을 바꾸지 않는다. 현재 `GlobalExceptionHandler`의 유효성 검증 실패는 HTTP 422, `ApiResponse` 오류 코드는 최상위 `errorCode`, `CategoryDataInitializer`와 V3 카테고리 데이터는 8개다. 과거 테스트의 HTTP 400·`data.code`·5개 기대값을 현행 코드에 맞춘 변경이며, 이 API 계약의 제품 적합성은 팀 리뷰가 필요하다.
- PR #7은 경험 커밋 뒤 분석 작업을 시작한다. PR #9는 실패 상태 `ERROR`와 소유자 수동 재시도, `PENDING` 재발견을 더한다. 현재 구현의 in-flight 집합은 JVM 메모리에 있으므로 다중 인스턴스 간 작업 선점은 없다. 단일 인스턴스 운영 전제 또는 분산 lease/claim 설계가 필요하다.

## 같은 HEAD 검증

- Windows Java 17, H2 MySQL 모드, 모의 AI HTTP: `mvn -B -ntp -o -Dmaven.repo.local=D:\My_Obsidian_Git\tmp\sidepick-m2-20261028 test`로 전체 **50/50** 통과, 실패·오류·건너뜀 0. 결합 브랜치의 최종 SHA와 GitHub CI 결과는 PR 생성 뒤 연결한다.
- CI의 별도 MySQL 8.4.8 작업은 PR #7의 전체 JPA 모델로 V4 이전 스키마를 전용 DB에 생성한다. 결합 HEAD에서 Flyway baseline 3 → V4, JPA `validate`, 합성 HTTP 경험 생성 실패의 `ERROR` 영속화, 서버 재시작 후 상태 유지, 소유자 재시도, 인위적 `PENDING` 뒤 재시작 시 재발견을 검사한다. Docker Desktop이 중지된 Windows 로컬에서 이 MySQL 작업을 실행했다고 주장하지 않는다.
- 이 검사는 PR #7 코드가 생성한 MySQL 스키마에서의 마이그레이션이며 운영 DB의 실제 이력·데이터를 복제하지 않는다. 사용자 DB는 읽거나 수정하지 않는다.
