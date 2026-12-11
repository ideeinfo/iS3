#!/usr/bin/env bash
set -Eeuo pipefail

environment=${1:?缺少生产环境文件}
override=${2:-}
repo=$(cd -- "$(dirname -- "$0")/../.." && pwd)
compose=(docker compose --project-directory "$repo" --env-file "$environment" -p is3-production
  -f "$repo/docker-compose.prod.yml")
if [[ -n "$override" ]]; then compose+=(-f "$override"); fi
"${compose[@]}" config --quiet
"${compose[@]}" up -d --no-build --pull never --wait --wait-timeout 200
"${compose[@]}" exec -T api sh -ec '
  test "$IS3_MODE" = production
  for prefix in api poc; do
    status=$(curl -sS --max-time 8 -o /dev/null -w "%{http_code}" "http://127.0.0.1:8080/$prefix/v1/auth/me")
    test "$status" = 401
  done
'
"${compose[@]}" ps
