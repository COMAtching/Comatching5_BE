#!/usr/bin/env bash
# 운영 compose 를 손으로 다룰 때 쓴다. 서비스별 이미지 태그(.env.images)를 빠뜨리지 않게 한다.
#   ./deploy/compose.sh ps
#   ./deploy/compose.sh up -d --no-build
set -euo pipefail
cd "$(dirname "$0")/.."
exec docker compose -f docker-compose.prod.yml --env-file .env.prod --env-file .env.images "$@"
