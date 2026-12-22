# AI 검증기

열린 PR 을 Codex 로 역할별 검증하고, 결과를 상태 체크(`AI 게이트`)와 PR 댓글로 남긴다.
아직 필수 체크가 아니므로 실패해도 머지를 막지 않는다.

## 왜 GitHub Actions 가 아니라 Mac 에서 도나

Codex 구독으로 돌리기 때문이다. OpenAI 는 구독 로그인 파일(`auth.json`)을 공개 저장소의
CI 에서 쓰지 말라고 안내한다([문서](https://learn.chatgpt.com/docs/auth/ci-cd-auth)). 그래서
로그인된 Mac 에서 실행하고 결과만 GitHub 에 올린다. Mac 이 꺼져 있거나 잠들어 있으면
검증이 밀리고, 다시 켜지면 이어서 처리한다.

## 설치

```bash
codex login          # ChatGPT 계정
gh auth login        # 이 계정 이름으로 댓글과 상태가 올라간다
./tools/ai-review/install.sh               # 2분마다 새 PR 확인
./tools/ai-review/install.sh --uninstall   # 해제
```

`main` 의 검증기를 `~/.comatching-ai-review/repo` 에 따로 받아 실행한다. 이 폴더가 `main` 에
머지된 뒤에 설치한다. 로그는 `~/.comatching-ai-review/review.log` 에 있다.

```bash
python3 tools/ai-review/review.py --pr 120             # 다시 검증
python3 tools/ai-review/review.py --pr 120 --dry-run   # 게시하지 않고 출력만
```

## 역할

| 역할 | 실행 조건 |
|---|---|
| 정확성·설계 | 코드가 바뀐 모든 PR |
| 서비스 간 계약 | `common-module`, 내부 API, DTO·enum, Kafka, 서비스 설정 |
| DB·운영 | 마이그레이션, 엔티티, 리포지토리, 설정, compose, 워크플로 |
| 보안·결제 | 인증·세션·권한 검사, 게이트웨이, 컨트롤러, 관리자, 주문·아이템, 워크플로 |

조건은 `roles.json`, 관점은 `prompts/` 에서 고친다.

## 판정

모델이 아니라 `review.py` 가 판정한다.

- `failure`: blocker 또는 major 가 하나라도 있다.
- `error`: 역할 하나라도 끝내지 못했다(지적이 이미 나왔더라도). 실행 실패, 형식 오류, 검토하지 않은 파일, 너무 큰 PR. 같은 커밋을 자동으로 두 번까지
  시도하고, 그 뒤에는 `--pr` 로 직접 실행한다.
- `success`: 모든 역할이 담당 파일을 빠짐없이 검토했고 blocker 와 major 가 없다.

문서·이미지·바이너리는 검증하지 않고 댓글에 개수를 적는다.

## 안전장치

- 저장소에 쓰기 권한이 있는 사람의 브랜치만 검증한다. 포크 PR 은 실행하지 않는다.
- Codex 는 PR 소스의 임시 사본과 시스템 도구만 읽을 수 있다. 홈 디렉터리, 파일 쓰기, 네트워크는
  막혀 있다. PR 의 코드를 빌드하거나 실행하지 않는다.
- PR 안의 `AGENTS.md` 는 지시로 읽지 않는다.
- 댓글에서 비밀값 형태의 문자열과 `@` 멘션을 지운다.

## 성능 측정

```bash
python3 tools/ai-review/eval/run.py
```

실제 코드에 버그를 심은 변경 6건과 정상 변경 2건을 검증한다. 프롬프트나 모델을 바꾸면 다시
돌린다. 2026-12-22 결과는 버그 6/6 검출, 정상 변경 2/2 통과다. 사례가 적고 변경도 작으므로
큰 PR 의 오탐률로 해석하면 안 된다.

게이트를 필수로 바꾸기 전에 실제 PR 에서 blocker·major 지적이 맞았는지 기록해 오탐률을 확인한다.
