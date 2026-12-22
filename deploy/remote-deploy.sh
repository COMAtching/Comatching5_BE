#!/usr/bin/env bash
# EC2 에서 실행된다. 지정한 커밋을 배포하고, 정상 확인에 실패하면 마지막 정상 상태로 되돌린다.
#   remote-deploy.sh <커밋 SHA> "<교체할 서비스 목록>" <이미지 태그> [계획의 기준 커밋]
#
# 이미지 태그는 빌드마다 다르다. 커밋 SHA 만 쓰면 같은 커밋을 다시 빌드할 때 정상 이미지를
# 덮어써 되돌릴 대상이 사라진다.
#
# 기준 커밋을 주면 지금 배포된 커밋과 같을 때만 진행한다. 오래된 실행을 다시 돌리면 그때의
# 계획과 승인으로 최신 배포를 덮어쓰게 되기 때문이다.
#
# 되돌리는 것은 이미지와 compose 설정뿐이다. DB 변경은 되돌리지 않는다.
#
# 저장소가 공개라 Actions 로그도 공개된다. 컨테이너 로그를 여기서 출력하지 않는다.
set -euo pipefail

SHA=${1:?배포할 커밋 SHA 가 필요하다}
read -r -a TARGETS <<< "${2:-}"
TAG=${3:?이미지 태그가 필요하다}
EXPECTED=${4:-}

APPS=(user-service matching-service chat-service item-service notification gateway-service)
IMAGES=.env.images
STATE=.env.images.good   # 마지막으로 정상 확인된 커밋(DEPLOYED_SHA)과 태그
HEALTH_TIMEOUT=${HEALTH_TIMEOUT:-420}
POLL_INTERVAL=${POLL_INTERVAL:-5}
SMOKE_URL=${SMOKE_URL:-http://127.0.0.1:8080/api/public/operations}

# 멈춘 명령이 SSH 제한 시간을 다 쓰면 롤백할 기회가 없다. macOS 테스트에는 timeout 이 없다.
limit() {
  local seconds=$1; shift
  if command -v timeout > /dev/null; then timeout "$seconds" "$@"; else "$@"; fi
}

compose() {
  local seconds=30
  case "$1" in pull) seconds=300 ;; stop) seconds=60 ;; up) seconds=${UP_TIMEOUT:-600} ;; esac
  limit "$seconds" docker compose -f docker-compose.prod.yml --env-file .env.prod --env-file "$IMAGES" "$@"
}

# user-service -> TAG_USER_SERVICE
tag_name() { echo "TAG_$(echo "$1" | tr 'a-z-' 'A-Z_')"; }

# 인자로 받은 서비스가 모두 정상이 될 때까지 기다린다.
wait_healthy() {
  local deadline=$((SECONDS + HEALTH_TIMEOUT)) app id status waiting
  while :; do
    waiting=()
    for app in "$@"; do
      id=$(compose ps -aq "$app" 2>/dev/null || true)
      status=missing
      [ -z "$id" ] || status=$(limit 30 docker inspect -f '{{.State.Health.Status}}' "$id" 2>/dev/null || echo unknown)
      [ "$status" = healthy ] || waiting+=("$app=$status")
    done
    [ ${#waiting[@]} -gt 0 ] || return 0
    if [ $SECONDS -ge $deadline ]; then
      echo "정상 상태가 되지 않은 서비스: ${waiting[*]}"
      return 1
    fi
    sleep "$POLL_INTERVAL"
  done
}

# 헬스체크는 컨테이너 안쪽만 본다. 게이트웨이 -> 사용자 서비스 -> DB 경로는 실제 요청으로 확인한다.
# curl -f 는 로그인 페이지로 보내는 3xx 를 성공으로 보므로 응답 내용까지 확인한다.
smoke() {
  local attempt
  for attempt in 1 2 3 4 5; do
    if curl -fsS --max-time 10 "$SMOKE_URL" 2>/dev/null | grep -q '"SHOP_PAYMENT"'; then return 0; fi
    sleep "$POLL_INTERVAL"
  done
  echo "스모크 테스트 실패: $SMOKE_URL"
  return 1
}

# if 조건 안에서는 set -e 가 꺼지므로 && 로 이어 붙인다.
# up 은 로컬에 없는 이미지만 받는다. 롤백할 이전 이미지는 로컬에 남아 있으므로
# 레지스트리에 장애가 있어도 되돌릴 수 있다.
#
# 알림 서비스는 메일을 보낼 때 회원 서비스를 부르고, 7초 안에 응답이 없으면 이벤트를 DLT 로
# 넘긴다. 회원 서비스를 바꾸는 동안에는 소비를 멈춰 이벤트가 Kafka 에서 기다리게 한다.
start() {
  case " ${TARGETS[*]:-} " in *" user-service "*)
    compose stop notification && compose up -d --no-build user-service && wait_healthy user-service || return 1 ;;
  esac
  compose up -d --no-build && wait_healthy "${APPS[@]}" && smoke
}

# 교체할 서비스만 받는다. 나머지까지 받으면 같은 태그로 다시 올라온 이미지가 섞일 수 있다.
pull_targets() { [ ${#TARGETS[@]} -eq 0 ] || compose pull -q "${TARGETS[@]}"; }

restore() {
  git reset -q --hard "$GOOD_SHA"
  cp "$STATE" "$IMAGES"
}

is_sha() { [[ $1 =~ ^[0-9a-f]{40}$ ]]; }

is_sha "$SHA" || { echo "커밋 SHA 형식이 아니다: $SHA"; exit 1; }
[[ $TAG =~ ^[0-9a-zA-Z._-]+$ ]] || { echo "이미지 태그 형식이 아니다: $TAG"; exit 1; }
for app in ${TARGETS[@]+"${TARGETS[@]}"}; do
  case " ${APPS[*]} " in *" $app "*) ;; *) echo "알 수 없는 서비스: $app"; exit 1 ;; esac
done

# 처음 한 번: 지금까지 쓰던 공통 태그(IMAGE_TAG)를 서비스별 태그로 옮긴다.
# latest 는 어떤 버전인지 알 수 없어 되돌릴 기준이 되지 못한다.
# 다른 서버에서 .env.images 를 복사해 왔다면 서비스별 태그를 그대로 쓴다.
if [ ! -f "$STATE" ] && [ -f "$IMAGES" ]; then
  cp "$IMAGES" "$STATE"
elif [ ! -f "$STATE" ]; then
  current=$(sed -n 's/^IMAGE_TAG=//p' .env.prod | tail -1)
  is_sha "$current" || {
    echo ".env.prod 의 IMAGE_TAG 를 지금 떠 있는 버전의 커밋 SHA(40자)로 바꾼 뒤 다시 실행한다."; exit 1; }
  { echo "DEPLOYED_SHA=$current"
    for app in "${APPS[@]}"; do echo "$(tag_name "$app")=$current"; done; } > "$STATE.tmp"
  mv "$STATE.tmp" "$STATE"
fi
GOOD_SHA=$(sed -n 's/^DEPLOYED_SHA=//p' "$STATE")
is_sha "$GOOD_SHA" || { echo "$STATE 가 손상됐다."; exit 1; }

if [ -n "$EXPECTED" ] && [ "$EXPECTED" != "$GOOD_SHA" ]; then
  echo "계획의 기준(${EXPECTED:0:10})과 지금 배포된 커밋(${GOOD_SHA:0:10})이 다르다."
  echo "오래된 실행이면 무시한다. 최신 실행이면 deploy 워크플로를 수동 실행해 전체를 다시 배포한다."
  exit 1
fi

# 이전 배포가 도중에 끊겼을 수 있으므로 디스크의 태그가 아니라 정상 상태에서 시작한다.
interrupted=no
[ ! -f "$IMAGES" ] || cmp -s "$IMAGES" "$STATE" || interrupted=yes
next=$(cat "$STATE")
for app in ${TARGETS[@]+"${TARGETS[@]}"}; do
  name=$(tag_name "$app")
  next=$(sed "s|^$name=.*|$name=$TAG|" <<< "$next")
done
next=$(sed "s|^DEPLOYED_SHA=.*|DEPLOYED_SHA=$SHA|" <<< "$next")
git reset -q --hard "$SHA"
printf '%s\n' "$next" > "$IMAGES"

echo "배포: ${SHA:0:10} / 교체: ${TARGETS[*]:-없음}"
if ! pull_targets; then
  restore
  echo "이미지를 받지 못했다. 컨테이너는 건드리지 않았다."
  # 이전 배포가 도중에 끊긴 상태였다면 컨테이너도 정상 버전으로 되돌린다.
  if [ $interrupted = yes ]; then start || echo "이전 버전으로 되돌리지도 못했다. EC2 확인이 필요하다."; fi
  exit 1
fi
if start; then
  # 커밋과 태그를 한 파일로 바꿔치기한다. 도중에 끊겨도 둘이 어긋나지 않는다.
  cp "$IMAGES" "$STATE.tmp"
  mv "$STATE.tmp" "$STATE"
  # 태그가 붙은 옛 이미지까지 지운다. 남겨 두면 29GB 디스크가 찬다(2026-08-26).
  # 되돌릴 때는 GHCR 에서 다시 받는다.
  docker image prune -af > /dev/null || true
  echo "배포 완료"
  exit 0
fi

echo "배포 실패. ${GOOD_SHA:0:10} 로 되돌린다."
restore
if start; then
  docker image prune -af > /dev/null || true
  echo "롤백 완료. 서비스는 이전 버전으로 동작 중이다."
else
  echo "롤백도 실패했다. EC2 에 접속해 ./deploy/compose.sh ps 와 logs 를 확인해야 한다."
fi
exit 1
