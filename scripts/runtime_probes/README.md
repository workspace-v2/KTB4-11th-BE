# BE 준비·생존 probe (#6)

- GET /actuator/health/liveness: livenessState만 확인하며 DB/Redis 장애를 프로세스 재시작 사유로 사용하지 않는다.
- GET /actuator/health/readiness: readinessState/db/redis를 확인하며 준비되지 않으면503이다. 두 경로만 정확히 비인증 GET을 허용하며 /actuator/health/** 전체를 공개하지 않는다. details는 never를 유지한다.
- 기존 업무 API 인증과 access_token 쿠키 계약은 유지한다. 상태 endpoint의 접근 허용과 public ingress 노출은 별개이며 내부 probe 경로로만 라우팅한다.
- server.shutdown=graceful, spring.lifecycle.timeout-per-shutdown-phase=20s를 명시한다. 이 값은 phase별 예산이며 라우팅 제외 대기와 Pod 종료 유예를 함께 설계해야 한다.

RuntimeProbeTests는 실제 Actuator/보안 체인·H2와 가짜 Redis contributor를 사용해 probe 접근 범위, 업무/미등록 경로의401, Redis 장애 시 readiness503/liveness200·복구200을 검증한다. 실제 MySQL/Valkey 네트워크·SIGTERM은 Cloud#20의 격리 ARM64 이미지 시험과 구분한다.

기존60e0e56 ARM64 기준선은 계좌 API200·분리 probe401이었다. 이번 수정은 앱 설정/보안 경로와 회귀에 한정하며 스키마·업무 API·AI 메시지 계약·운영 환경은 변경하지 않는다. 실제 Java SIGTERM 종료 코드143은 shutdown hook·진행 중 요청 완료와 함께 판정한다. exit0만으로 제한해 정상 graceful 종료를 실패로 보지 않는다.

관련 https://github.com/workspace-v2/KTB4-11th-Cloud/issues/20
사용자가 최소 수정·검증을 별도 승인했고 workspace-v2 포크에서 AI가 후속 구현/검증을 지원했다. 운영 배포·Kubernetes·장기 부하 검증 완료를 뜻하지 않는다.
