#!/usr/bin/env bash
set +x
set -euo pipefail
umask 077

workspace="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)"

usage() {
  cat <<'EOF'
Usage: trial-vehicle-local.sh prepare|vehicle-start|vehicle-stop

Create a private directory with mktemp -d, export IS3_TRIAL_VEHICLE_STATE_DIR,
then run prepare. It creates vehicle.session in that directory without
starting containers. Use that file as IS3_TEST_VEHICLE_FILE.

IS3_TEST_VEHICLE_URL defaults to http://127.0.0.1:28580. Set it before prepare
to choose another IPv4 loopback port. IS3_E2E_IMAGE_PROJECT can select a
different prebuilt image prefix. Use the same driver for start and stop
during the bridge acceptance case.
EOF
}

fail() {
  printf 'Vehicle trial: %s\n' "$*" >&2
  exit 1
}

if [[ "${1:-}" == --help || "${1:-}" == -h ]]; then
  usage
  exit 0
fi
[[ $# == 1 ]] || { usage >&2; exit 2; }
case "$1" in
  prepare|vehicle-start|vehicle-stop) ;;
  *) usage >&2; exit 2 ;;
esac

requested_state="${IS3_TRIAL_VEHICLE_STATE_DIR:-}"
[[ -n "$requested_state" && ! -L "$requested_state" ]] || fail 'Specify a private state directory made with mktemp -d.'
state="$(cd "$requested_state" && pwd -P)" || fail 'The private state directory must already exist.'
python3 - "$state" <<'PY'
import os
import sys
from pathlib import Path

state = Path(sys.argv[1]).stat()
if state.st_uid != os.geteuid() or state.st_mode & 0o077:
    sys.exit("Vehicle trial: the state directory must be private and owned by the current user.")
PY

runtime="$state/runtime"
token_file="$state/vehicle.session"
lock="$state/.driver-lock"
mkdir -- "$lock" 2>/dev/null || fail 'Another driver operation owns this state directory.'
preparing=false
starting=false

remove_state() {
  rm -f -- "$runtime/compose.env" "$runtime/engine" "$runtime/engine-id" \
    "$runtime/project" "$runtime/url" "$token_file"
  rmdir -- "$runtime"
}

unlock() {
  local result=$?
  if "$starting" && (( result != 0 )); then
    stop_vehicle || printf 'Vehicle trial: rerun vehicle-stop to retry cleanup.\n' >&2
  fi
  if "$preparing" && [[ -d "$runtime" ]]; then remove_state || true; fi
  rmdir -- "$lock" || true
  return "$result"
}
trap unlock EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

local_engine() {
  [[ "$1" == unix:///* && -S "${1#unix://}" ]] || fail 'A local Docker Unix socket is required.'
}

docker_local() {
  env -i PATH="$PATH" HOME="$HOME" DOCKER_CONFIG="${DOCKER_CONFIG:-$HOME/.docker}" \
    docker --host "$engine" "$@"
}

compose() {
  docker_local compose --env-file "$runtime/compose.env" -p "$project" \
    -f "$workspace/docker-compose.poc.yml" -f "$workspace/deploy/compose.trial-vehicle.yml" "$@"
}

prepare_vehicle() {
  [[ ! -e "$runtime" && ! -L "$runtime" && ! -e "$token_file" && ! -L "$token_file" ]] ||
    fail 'Prepare a new state directory for each bridge trial.'
  local origin="${IS3_TEST_VEHICLE_URL:-http://127.0.0.1:28580}" port image_project engine_id
  image_project="${IS3_E2E_IMAGE_PROJECT:-is3-r3-acceptance-build}"
  [[ "$origin" =~ ^http://127\.0\.0\.1:([1-9][0-9]{0,4})$ ]] || fail 'Set IS3_TEST_VEHICLE_URL to http://127.0.0.1:PORT.'
  port="${BASH_REMATCH[1]}"
  (( port <= 65535 )) || fail 'Invalid vehicle web port.'
  [[ "$image_project" =~ ^[a-z0-9][a-z0-9._:/-]*$ ]] || fail 'Invalid prebuilt image prefix.'

  engine="${DOCKER_HOST:-$(docker context inspect --format '{{ .Endpoints.docker.Host }}')}"
  local_engine "$engine"
  engine_id="$(docker_local info --format '{{.ID}}')"
  [[ -n "$engine_id" ]] || fail 'Unable to identify the local Docker engine.'

  mkdir -- "$runtime"
  preparing=true
  project="is3-13a-vehicle-$(openssl rand -hex 8)"
  local signing_key db_password professional_token
  [[ -n "${IS3_AUTH_SEED_PASSWORD:-}" ]] || fail 'Provide the isolated trial account password through IS3_AUTH_SEED_PASSWORD.'
  signing_key="$(openssl rand -base64 32)"
  db_password="$(openssl rand -hex 24)"
  professional_token="$(openssl rand -hex 32)"
  printf '%s\n' \
    "IS3_TRIAL_VEHICLE_IMAGE_PROJECT=$image_project" \
    "IS3_TRIAL_VEHICLE_WEB_PORT=$port" \
    "IS3_MODE=sandbox" "IS3_SITE=vehicle" "IS3_SEED_ENABLED=true" \
    "IS3_DEMO_CLOCK=2026-11-16T08:36:00+08:00" \
    "IS3_SESSION_SIGNING_KEY_BASE64=$signing_key" \
    "IS3_DB_PASSWORD=$db_password" "IS3_PRO_WORKER_TOKEN=$professional_token" >"$runtime/compose.env"
  python3 - <<'PY_PASSWORD' >>"$runtime/compose.env"
import os

password = os.environ["IS3_AUTH_SEED_PASSWORD"]
print("IS3_AUTH_SEED_PASSWORD='" + password.replace("'", "\\'") + "'")
PY_PASSWORD
  printf '%s\n' "$engine" >"$runtime/engine"
  printf '%s\n' "$engine_id" >"$runtime/engine-id"
  printf '%s\n' "$project" >"$runtime/project"
  printf '%s\n' "$origin" >"$runtime/url"

  compose config -q
  # Downloading BRIDGE requires a project-wide grant until assets carry object scope.
  IS3_MODE=sandbox IS3_SESSION_SIGNING_KEY_BASE64="$signing_key" \
    python3 "$workspace/scripts/issue-sandbox-session.py" --project PRJ-BRIDGE --principal "$project" \
      --role viewer --role research --all-objects \
      --ttl-seconds 900 --output "$token_file"
  preparing=false
  printf 'Vehicle trial prepared for %s. Session file: %s\n' "$origin" "$token_file"
}

load_vehicle() {
  [[ -d "$runtime" && ! -L "$runtime" ]] || fail 'Run prepare before starting the vehicle.'
  engine="$(cat "$runtime/engine")"
  project="$(cat "$runtime/project")"
  origin="$(cat "$runtime/url")"
  [[ "$project" =~ ^is3-13a-vehicle-[a-f0-9]{16}$ && "$origin" =~ ^http://127\.0\.0\.1:[0-9]+$ ]] ||
    fail 'Invalid vehicle state.'
  local_engine "$engine"
  [[ "$(docker_local info --format '{{.ID}}')" == "$(cat "$runtime/engine-id")" ]] ||
    fail 'The prepared state belongs to a different Docker engine.'
}

stop_vehicle() {
  compose down --volumes || return
  remove_state || return
  printf 'Stopped and cleared the temporary vehicle project %s.\n' "$project"
}

start_vehicle() {
  if [[ "${IS3_TEST_VEHICLE_URL:-$origin}" != "$origin" ||
        ! "${IS3_TEST_VEHICLE_FILE:-$token_file}" -ef "$token_file" ]]; then
    fail 'The browser runner must use this vehicle origin and session.'
  fi
  [[ -s "$token_file" ]] || fail 'The prepared vehicle session is missing.'
  starting=true
  if ! compose up -d --no-build --pull never --wait --wait-timeout 90 is3-web stub-tongyan-algo; then
    fail 'The vehicle stack failed to start.'
  fi

  local attempt bearer status account_ready
  bearer="$(cat "$token_file")"
  for ((attempt=0; attempt<45; attempt++)); do
    if status="$(printf 'Authorization: Bearer %s\n' "$bearer" |
      curl --silent --fail --noproxy '*' --max-time 2 --header @- --output /dev/null --write-out '%{http_code}' \
        "$origin/poc/v1/assets/BRIDGE/versions/1/content")" && [[ "$status" == 200 ]]; then
      # 资产就绪后，仍需等待车载测试账号的密码摘要事务提交。
      account_ready="$(compose exec -T -e 'PGOPTIONS=-c default_transaction_read_only=on' stub-data-pg \
        psql -XqAt -v ON_ERROR_STOP=1 -U is3 -d is3_poc -c \
        "SELECT EXISTS (SELECT 1 FROM user_account WHERE account_id='POC-FIELD' AND password_hash IS NOT NULL)" 2>/dev/null)" ||
        account_ready=''
      if [[ "$account_ready" == t ]]; then
        starting=false
        printf 'Vehicle API and field login ready at %s.\n' "$origin"
        return 0
      fi
    fi
    [[ "$status" != 401 && "$status" != 403 ]] || fail 'The prepared session cannot read the vehicle bridge asset.'
    sleep 1
  done
  fail 'The vehicle bridge sample or field login did not become ready. Check the prebuilt images and session lifetime.'
}

case "$1" in
  prepare) prepare_vehicle ;;
  vehicle-start)
    load_vehicle
    start_vehicle
    ;;
  vehicle-stop)
    if [[ -d "$runtime" ]]; then
      load_vehicle
      stop_vehicle
    fi
    ;;
esac
