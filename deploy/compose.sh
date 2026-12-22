#!/usr/bin/env bash
# 운영 compose 를 손으로 다룰 때 쓴다. 서비스별 이미지 태그(.env.images)를 빠뜨리지 않게 한다.
#   ./deploy/compose.sh ps
#   ./deploy/compose.sh up -d --no-build
#
# 새 서버에서 직접 빌드해 띄울 때는 먼저 태그를 정한다. 이미 있으면 덮어쓰지 않는다.
#   ./deploy/compose.sh init "$(git rev-parse HEAD)"
#   ./deploy/compose.sh up -d --build
# CI 가 만든 이미지로 옮길 때는 init 대신 기존 서버의 .env.images 를 복사한다. CI 는 바뀐
# 서비스의 이미지만 올리므로 태그가 서비스마다 다르다.
set -euo pipefail
cd "$(dirname "$0")/.."

if [ "${1:-}" = init ]; then
  [[ ${2:-} =~ ^[0-9a-f]{40}$ ]] || { echo "커밋 SHA(40자)가 필요하다. 이 자리에서 빌드한다면 git rev-parse HEAD"; exit 1; }
  [ ! -f .env.images ] || { echo ".env.images 가 이미 있다"; exit 1; }
  { echo "DEPLOYED_SHA=$2"
    for name in USER_SERVICE MATCHING_SERVICE CHAT_SERVICE ITEM_SERVICE NOTIFICATION GATEWAY_SERVICE; do
      echo "TAG_$name=$2"
    done; } > .env.images
  echo ".env.images 를 만들었다. CI 배포를 쓰려면 .env.prod 의 IMAGE_TAG 에도 같은 SHA 를 적는다."
  exit 0
fi

[ -f .env.images ] || { echo ".env.images 가 없다. 먼저 ./deploy/compose.sh init <커밋 SHA>"; exit 1; }
exec docker compose -f docker-compose.prod.yml --env-file .env.prod --env-file .env.images "$@"
