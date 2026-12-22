#!/usr/bin/env bash
# EC2 에서 실행된다. 지정한 커밋을 배포하고, 정상 확인에 실패하면 마지막 정상 상태로 되돌린다.
#   remote-deploy.sh <커밋 SHA> "<교체할 서비스 목록>"
#
# 되돌리는 것은 이미지와 compose 설정뿐이다. DB 변경은 되돌리지 않는다.
#
# 저장소가 공개라 Actions 로그도 공개된다. 컨테이너 로그를 여기서 출력하지 않는다.
set -euo pipefail

SHA=${1:?배포할 커밋 SHA 가 필요하다}
read -r -a TARGETS <<< "${2:-}"

APPS=(user-service matching-service chat-service item-service notification gateway-service)
IMAGES=.env.images
STATE=.deploy-state   # 마지막으로 정상 확인된 커밋과 태그
HEALTH_TIMEOUT=${HEALTH_TIMEOUT:-420}
POLL_INTERVAL=${POLL_INTERVAL:-5}
SMOKE_URL=${SMOKE_URL:-http://127.0.0.1:8080/api/public/operations}

compose() {
  docker compose -f docker-compose.prod.yml --env-file .env.prod --env-file "$IMAGES" "$@"
}

# user-service -> TAG_USER_SERVICE
tag_name() { echo "TAG_$(echo "$1" | tr 'a-z-' 'A-Z_')"; }

wait_healthy() {
  local deadline=$((SECONDS + HEALTH_TIMEOUT)) app id status waiting
  while :; do
    waiting=()
    for app in "${APPS[@]}"; do
      id=$(compose ps -aq "$app" 2>/dev/null || true)
      status=missing
      [ -z "$id" ] || status=$(docker inspect -f '{{.State.Health.Status}}' "$id" 2>/dev/null || echo unknown)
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
smoke() {
  local attempt
  for attempt in 1 2 3 4 5; do
    curl -fsS --max-time 10 -o /dev/null "$SMOKE_URL" && return 0
    sleep "$POLL_INTERVAL"
  done
  echo "스모크 테스트 실패: $SMOKE_URL"
  return 1
}

# if 조건 안에서는 set -e 가 꺼지므로 && 로 이어 붙인다.
apply() {
  compose pull -q "${APPS[@]}" && compose up -d --no-build && wait_healthy && smoke
}

save_state() {
  mkdir -p "$STATE"
  cp "$IMAGES" "$STATE/images"
  git rev-parse HEAD > "$STATE/sha"
}

# 처음 한 번: 지금까지 쓰던 공통 태그(IMAGE_TAG)를 서비스별 태그로 옮긴다.
if [ ! -f "$IMAGES" ]; then
  current=$(sed -n 's/^IMAGE_TAG=//p' .env.prod | tail -1)
  for app in "${APPS[@]}"; do echo "$(tag_name "$app")=${current:-latest}"; done > "$IMAGES"
fi
# 이전 배포가 도중에 끊겼다면 지금 디스크의 상태는 믿을 수 없다. 저장된 정상 상태를 우선한다.
[ -f "$STATE/sha" ] || save_state
GOOD_SHA=$(cat "$STATE/sha")

git reset -q --hard "$SHA"
cp "$STATE/images" "$IMAGES"
for app in ${TARGETS[@]+"${TARGETS[@]}"}; do
  name=$(tag_name "$app")
  grep -q "^$name=" "$IMAGES" || { echo "알 수 없는 서비스: $app"; git reset -q --hard "$GOOD_SHA"; exit 1; }
  sed "s|^$name=.*|$name=$SHA|" "$IMAGES" > "$IMAGES.tmp" && mv "$IMAGES.tmp" "$IMAGES"
done

echo "배포: ${SHA:0:10} / 교체: ${TARGETS[*]:-없음}"
if apply; then
  save_state
  # 태그가 붙은 옛 이미지까지 지운다. 남겨 두면 29GB 디스크가 찬다(2026-08-26).
  # 되돌릴 때는 GHCR 에서 다시 받는다.
  docker image prune -af > /dev/null || true
  echo "배포 완료"
  exit 0
fi

echo "배포 실패. ${GOOD_SHA:0:10} 로 되돌린다."
git reset -q --hard "$GOOD_SHA"
cp "$STATE/images" "$IMAGES"
if apply; then
  docker image prune -af > /dev/null || true
  echo "롤백 완료. 서비스는 이전 버전으로 동작 중이다."
else
  echo "롤백도 실패했다. EC2 에 접속해 ./deploy/compose.sh ps 와 logs 를 확인해야 한다."
fi
exit 1
