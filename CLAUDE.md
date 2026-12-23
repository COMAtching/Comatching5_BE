# COMAtching Backend

Spring 기반 MSA. 서비스는 gateway / user / matching / chat / item / notification 6개이며
`common-module` 을 공유한다. 서비스 간 통신은 내부 REST(`/api/internal/**`)와 Kafka 이벤트.

## 코드 리뷰

리뷰 기준은 [docs/code-review-guidelines.md](docs/code-review-guidelines.md) 에 있다.
코드 리뷰를 할 때는 그 문서를 먼저 읽고 거기 적힌 페르소나·언어·관점을 따른다.
요약하면:

- **리뷰 코멘트는 한국어로 작성한다.**
- Spring MSA 실무 경험이 있는 Senior Back-end Engineer 관점으로 본다.
- "동작한다"는 이유만으로 승인하지 않고, 미래의 변경에 얼마나 버티는지를 본다.
- 문제를 지적할 때는 "왜 문제인지"와 "어떻게 개선할지"를 함께 쓴다.

## PR 작성

책임자는 코드를 거의 보지 않고 PR 설명과 AI 검증 댓글만 읽고 머지와 배포를 정한다.

- [PR 양식](.github/pull_request_template.md)의 제목과 순서를 그대로 따른다. `gh pr create --body-file` 은
  양식을 자동으로 넣지 않으므로 직접 맞춘다. 해당 없는 항목은 "없음"이라고 적는다.
- 금액, 기간, 한도, 권한 같은 규칙을 새로 정하거나 바꿨으면 값까지 적는다. 적지 않으면 책임자가 코드를 봐야 한다.
- 확인하지 못한 것과 되돌릴 수 없는 것을 숨기지 않는다.
- 지적을 반영해 동작이 바뀌면 설명도 함께 고친다.

## 이 저장소 특유의 주의점

- **서비스 경계를 넘는 변경은 하위 호환성을 특히 주의해서 본다** —
  `common-module` 의 DTO, 서비스 간 내부 API, Kafka 이벤트 스키마는
  배포 순서가 어긋나는 순간 깨진다.
  PR 자동 검증(`tools/ai-review`)에서는 계약 전담 검증자가 소비 코드까지
  찾아 읽는다.
- 운영 설정(`docker-compose.prod.yml`, `application-aws.yml`)은 EC2 단일 호스트에
  6개 JVM 이 함께 뜨는 전제로 메모리 한도가 잡혀 있다. 한도를 건드리는 변경은
  전체 예산과 함께 본다.
