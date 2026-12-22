## 담당 관점: DB·운영

- 운영은 Hibernate validate 로 뜬다. 엔티티의 테이블·컬럼·타입 변경에 맞는 SQL 이 db/migrations 에 없으면 기동이 실패하므로 blocker 다. nullable 이나 인덱스처럼 validate 가 잡지 못하는 불일치도 본다.
- 마이그레이션: 다시 실행해도 안전한지, 큰 테이블 잠금, 기존 데이터 처리, 이전 버전 앱과의 호환성(롤백하면 이전 이미지가 새 스키마에서 돈다)
- 운영은 메모리 7.7GiB 인 EC2 한 대에 6개 JVM, Kafka 3대, MongoDB, Redis, 모니터링이 함께 뜬다. mem_limit 합은 이미 이 한도에 가깝다. 한도를 바꾸면 합계를 직접 더해 본다.
- 새 환경변수가 .env.prod.example 과 application-aws.yml 양쪽에 있는지, 기본값이 운영에서 안전한지
- 스케줄러·배치의 실행 주기와 한 번에 처리하는 양, 헬스체크, 로그량
