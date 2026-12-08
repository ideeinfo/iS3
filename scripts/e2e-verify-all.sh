#!/usr/bin/env bash
set -euo pipefail

targeted=false
case "$#:${1:-}" in
  0:) ;;
  1:--targeted) targeted=true ;;
  *) printf 'Usage: %s [--targeted]\n' "$0" >&2; exit 2 ;;
esac

workspace="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$workspace"
web="$workspace/services/is3-web"
official="$(cd "${IS3_E2E_OFFICIAL_CASE_ROOT:-$workspace/../同济两新项目/深化设计/测试数据集-三大验证案例}" && pwd)"
engine="${DOCKER_HOST:-$(docker context inspect --format '{{ .Endpoints.docker.Host }}')}"
case "$engine" in
  unix://*) ;;
  *) printf 'Step 12 requires a local Docker socket.\n' >&2; exit 2 ;;
esac

umask 077
runtime="$(mktemp -d "${TMPDIR:-/tmp}/is3-step12.XXXXXXXX")"
mounted="$(mktemp -d "$workspace/.is3-step12.XXXXXXXX")"
evidence="${IS3_E2E_EVIDENCE_DIR:-$runtime-evidence}"
mkdir -p "$evidence" "$mounted/samples"
evidence="$(cd "$evidence" && pwd)"
cp -Rp samples/. "$mounted/samples"
chmod 755 "$mounted/samples"
export IS3_TEST_SAMPLES="$mounted/samples"
export IS3_E2E_OFFICIAL_CASE_ROOT="$official"
export IS3_E2E_IMAGE_PROJECT="${IS3_E2E_IMAGE_PROJECT:-is3-r3-acceptance-build}"
export IS3_E2E_FIXED_PROJECT="is3-e2e-fixed-$(basename "$runtime" | cut -d. -f2 | tr '[:upper:]' '[:lower:]')"
export IS3_E2E_VEHICLE_PROJECT="${IS3_E2E_FIXED_PROJECT/fixed/vehicle}"
export IS3_E2E_COMPOSE_BASE="$workspace/docker-compose.poc.yml"
export IS3_E2E_COMPOSE_OVERRIDE="$runtime/verify.yml"
export IS3_E2E_VEHICLE_OVERRIDE="$runtime/vehicle.yml"
export IS3_DEMO_CLOCK="2026-11-16T08:36:00+08:00"
export IS3_MODE=sandbox IS3_SITE=fixed IS3_SEED_ENABLED=true
# Step 12 always operates its own two local projects and their shared test issuer.
unset IS3_E2E_TRIAL_DRIVER IS3_E2E_VEHICLE_DRIVER IS3_TEST_VEHICLE_FILE
export DATA_BACKEND_MODE=edge_pg_stub S3_ENDPOINT=http://stub-s3-seaweed:8333
export PRO_ALGO_URL=http://stub-tongyan-algo:8081/mock/pro/v1 AGENT_PLATFORM_URL=http://stub-agent-harness:8083
export SUITGP_BASE_URL='' IS3_ASSETS_BUCKET=''
export IS3_SESSION_SIGNING_KEY_BASE64="$(openssl rand -base64 32)"
export IS3_DB_PASSWORD="$(openssl rand -hex 24)"
export IS3_AUTH_SEED_PASSWORD="$(openssl rand -hex 24)"
export IS3_AUTH_SHOW_TEST_ACCOUNTS=true
export IS3_AUTH_COOKIE_SECURE=false
export IS3_PRO_WORKER_TOKEN="$(openssl rand -hex 32)"
export IS3_IOT_ADAPTER_TOKEN="$(openssl rand -hex 32)"
export IS3_IOT_PROJECT_ID=PRJ-SHATIN IS3_GATEWAY_ID=GW-CPP-01
export IS3_MQTT_ALLOWED_BROKERS=mqtt://127.0.0.1:1883
export IS3_E2E_FIXED_WEB_PORT="${IS3_E2E_FIXED_WEB_PORT:-28480}"
export IS3_E2E_FIXED_API_PORT="${IS3_E2E_FIXED_API_PORT:-28481}"
export IS3_E2E_VEHICLE_WEB_PORT="${IS3_E2E_VEHICLE_WEB_PORT:-28580}"
export IS3_E2E_VEHICLE_API_PORT="${IS3_E2E_VEHICLE_API_PORT:-28581}"
export IS3_WEB_URL="http://127.0.0.1:$IS3_E2E_FIXED_WEB_PORT"
export IS3_TEST_VEHICLE_URL="http://127.0.0.1:$IS3_E2E_VEHICLE_WEB_PORT"
export IS3_E2E_API_URL="http://127.0.0.1:$IS3_E2E_FIXED_API_PORT"
export IS3_E2E_VEHICLE_API_URL="http://127.0.0.1:$IS3_E2E_VEHICLE_API_PORT"

cat >"$IS3_E2E_COMPOSE_OVERRIDE" <<'YAML'
services:
  is3-base-api:
    image: ${IS3_E2E_IMAGE_PROJECT}-is3-base-api
    environment:
      IS3_SEED_OFFICIAL_CASE_ROOT: /official
    ports: !override
      - "127.0.0.1:${IS3_E2E_FIXED_API_PORT}:8080"
    volumes:
      - "${IS3_TEST_SAMPLES}:/samples:ro"
      - "${IS3_E2E_OFFICIAL_CASE_ROOT}:/official:ro"
  is3-web:
    image: ${IS3_E2E_IMAGE_PROJECT}-is3-web
    ports: !override
      - "127.0.0.1:${IS3_E2E_FIXED_WEB_PORT}:80"
  is3-iot-cpp-gateway:
    image: ${IS3_E2E_IMAGE_PROJECT}-is3-iot-cpp-gateway
    network_mode: service:mosquitto-mqtt
    ports: !reset []
  is3-iot-py-service:
    image: ${IS3_E2E_IMAGE_PROJECT}-is3-iot-py-service
    ports: !reset []
  stub-agent-harness:
    image: ${IS3_E2E_IMAGE_PROJECT}-stub-agent-harness
    ports: !reset []
  stub-tongyan-algo:
    image: ${IS3_E2E_IMAGE_PROJECT}-stub-tongyan-algo
    ports: !reset []
    volumes:
      - "${IS3_TEST_SAMPLES}:/samples:ro"
  stub-data-pg:
    image: ${IS3_E2E_IMAGE_PROJECT}-stub-data-pg
YAML
if [[ -n "${IS3_E2E_EXTERNAL_IMAGE_PROJECT:-}" ]]; then
  cat >>"$IS3_E2E_COMPOSE_OVERRIDE" <<'YAML'
  stub-s3-seaweed:
    image: ${IS3_E2E_EXTERNAL_IMAGE_PROJECT}-stub-s3-seaweed
  valkey-bus:
    image: ${IS3_E2E_EXTERNAL_IMAGE_PROJECT}-valkey-bus
  mosquitto-mqtt:
    image: ${IS3_E2E_EXTERNAL_IMAGE_PROJECT}-mosquitto-mqtt
YAML
fi
cat >"$IS3_E2E_VEHICLE_OVERRIDE" <<'YAML'
services:
  is3-base-api:
    environment:
      IS3_SITE: vehicle
    ports: !override
      - "127.0.0.1:${IS3_E2E_VEHICLE_API_PORT}:8080"
  is3-web:
    ports: !override
      - "127.0.0.1:${IS3_E2E_VEHICLE_WEB_PORT}:80"
YAML

fixed() {
  docker compose -p "$IS3_E2E_FIXED_PROJECT" -f "$IS3_E2E_COMPOSE_BASE" -f "$IS3_E2E_COMPOSE_OVERRIDE" "$@"
}
vehicle() {
  docker compose -p "$IS3_E2E_VEHICLE_PROJECT" -f "$IS3_E2E_COMPOSE_BASE" -f "$IS3_E2E_COMPOSE_OVERRIDE" -f "$IS3_E2E_VEHICLE_OVERRIDE" "$@"
}
snapshot_images() {
  local configured images image info platform image_id count=0
  configured="$(fixed config --images)" || return 1
  images="$(while IFS= read -r image; do
    [[ -n "$image" ]] || continue
    if [[ "$image" != *@* && "${image##*/}" != *:* ]]; then image+=:latest; fi
    printf '%s\n' "$image"
  done <<<"$configured" | LC_ALL=C sort -u)" || return 1

  printf 'image\tplatform\tlocal image ID\n'
  while IFS= read -r image; do
    [[ -n "$image" ]] || continue
    info="$(docker image inspect --platform "$expected_platform" \
      --format '{{.Os}}/{{.Architecture}} {{.Id}}' -- "$image")" || return 1
    read -r platform image_id <<<"$info"
    if [[ "$platform" != "$expected_platform" || ! "$image_id" =~ ^sha256:[0-9a-f]{64}$ ]]; then
      printf 'Step 12 image %s has platform %s or an invalid image ID. Expected %s and a full image ID.\n' \
        "$image" "$platform" "$expected_platform" >&2
      return 1
    fi
    printf '%s\t%s\t%s\n' "$image" "$platform" "$image_id"
    count=$((count + 1))
  done <<<"$images"
  if [[ "$count" != 10 ]]; then
    printf 'Step 12 expects ten distinct fixed-site images, found %s.\n' "$count" >&2
    return 1
  fi
}

fixed_started=false
vehicle_started=false
cleanup() {
  local status=$?
  set +e
  if "$vehicle_started"; then vehicle down --volumes >>"$evidence/containers.log" 2>&1; fi
  if "$fixed_started"; then fixed down --volumes >>"$evidence/containers.log" 2>&1; fi
  rm -r -- "$runtime" "$mounted"
  return "$status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

expected_platform="${IS3_E2E_EXPECT_PLATFORM:-}"
up_options=(--no-build)
if [[ -n "$expected_platform" ]]; then
  if [[ ! "$expected_platform" =~ ^[a-z0-9][a-z0-9._-]*/[a-z0-9][a-z0-9._-]*$ ]]; then
    printf 'IS3_E2E_EXPECT_PLATFORM must use the os/arch format.\n' >&2
    exit 2
  fi
  up_options+=(--pull never)
fi

printf 'Step 12 evidence: %s\n' "$evidence"
pnpm install --frozen-lockfile
pnpm --filter is3-web typecheck
node scripts/check-ui-routes-and-i18n.mjs --all
fixed config -q
vehicle config -q
if [[ "${IS3_E2E_NO_BUILD:-0}" != 1 ]]; then
  fixed build 2>&1 | tee "$evidence/build.log"
fi
if [[ -n "$expected_platform" ]]; then
  snapshot_images >"$runtime/local-images.tsv"
  cp "$runtime/local-images.tsv" "$evidence/local-images.tsv"
fi
wait_ready() {
  local url="$1" compose="$2" count
  local official_assets_sql="SELECT (SELECT count(*) FROM asset_version WHERE version='1' AND storage_key LIKE 'official:%' AND ((project_id='PRJ-BRIDGE' AND asset_id IN ('BRIDGE-FBX','BRIDGE-CRACK-FBX','BRIDGE-CRACK-XLSX')) OR (project_id='PRJ-SIPING' AND asset_id IN ('BUILDINGS-FBX','BUILDINGS-XLSX','BUILDINGS-ANNUAL-XLSX')))) || ':' || (SELECT count(*) FROM user_account WHERE is_test_account AND password_hash IS NOT NULL AND status='active')"
  for _ in {1..100}; do
    if curl --silent --fail --noproxy '*' --max-time 2 "$url/actuator/health" >/dev/null; then
      count="$("$compose" exec -T -e 'PGOPTIONS=-c default_transaction_read_only=on' stub-data-pg \
        psql -XqAt -v ON_ERROR_STOP=1 -U is3 -d is3_poc -c "$official_assets_sql" 2>/dev/null)" || count=''
      if [[ "$count" == '6:11' ]]; then return; fi
    fi
    sleep 2
  done
  return 1
}
fixed_started=true
fixed up -d "${up_options[@]}"
if ! wait_ready "$IS3_E2E_API_URL" fixed; then fixed logs --tail 45 is3-base-api >"$evidence/fixed-startup.log"; exit 1; fi
fixed ps --format json >"$evidence/fixed-containers.ndjson"

issue() {
  local target="$1" project="$2" identity="$3"
  shift 3
  local flags=()
  for role in "$@"; do flags+=(--role "$role"); done
  python3 scripts/issue-sandbox-session.py --project "$project" --principal "$identity" \
    --all-objects --ttl-seconds 900 --output "$target.new" "${flags[@]}"
  mv "$target.new" "$target"
}
export IS3_TEST_SESSION_FILE="$runtime/coordinator.session"
export IS3_TEST_DRAFTER_FILE="$runtime/drafter.session"
export IS3_TEST_APPROVER_FILE="$runtime/approver.session"
export IS3_TEST_ASSISTANT_FILE="$runtime/assistant.session"
export IS3_TEST_BRIDGE_SESSION_FILE="$runtime/bridge.session"
export IS3_TEST_ENERGY_SESSION_FILE="$runtime/energy.session"
export IS3_TEST_VEHICLE_FILE="$runtime/vehicle.session"
export IS3_TEST_PUBLICATION_ID=PUB-STEP12-PAGE
export IS3_TEST_P22_CONTRACT_FIXTURE=1
export IS3_TEST_WORKER_FILE="$runtime/worker.session"
export IS3_TEST_ADAPTER_FILE="$runtime/adapter.session"
export IS3_TEST_SELF_SIGNER_FILE="$runtime/self-signer.session"
renew_sessions() {
  issue "$IS3_TEST_SESSION_FILE" PRJ-SHATIN step12-coordinator viewer project_admin iot_engineer operator
  issue "$IS3_TEST_DRAFTER_FILE" PRJ-SHATIN POC-DUTY operator viewer
  issue "$IS3_TEST_APPROVER_FILE" PRJ-SHATIN POC-AUTHORIZER authorizer viewer
  issue "$IS3_TEST_SELF_SIGNER_FILE" PRJ-SHATIN POC-DUTY authorizer
  issue "$IS3_TEST_WORKER_FILE" PRJ-SHATIN test-dispatch worker
  issue "$IS3_TEST_ADAPTER_FILE" PRJ-SHATIN test-terminal adapter
  issue "$IS3_TEST_ASSISTANT_FILE" PRJ-SHATIN POC-ASSISTANT config_assistant
  issue "$IS3_TEST_BRIDGE_SESSION_FILE" PRJ-BRIDGE POC-FIELD viewer project_admin iot_engineer operator
  issue "$IS3_TEST_ENERGY_SESSION_FILE" PRJ-SIPING step12-energy viewer project_admin iot_engineer operator
  issue "$IS3_TEST_VEHICLE_FILE" PRJ-BRIDGE POC-FIELD viewer operator
}

export IS3_E2E_STREAM_FILE="$runtime/official-stream.ndjson"
python3 "$official/04_模拟时序数据流生成器/stream_simulator.py" \
  --case all --sink stdout --steps 4 --interval-sec 0 --inject-anomalies >"$IS3_E2E_STREAM_FILE"
cp "$IS3_E2E_STREAM_FILE" "$evidence/official-stream.ndjson"
python3 - "$IS3_TEST_SAMPLES" "$official" "$IS3_E2E_STREAM_FILE" >"$evidence/test-data.sha256" <<'PY'
from hashlib import sha256
from pathlib import Path
import sys

def digest(path):
    with path.open('rb') as stream:
        hashed = sha256()
        for chunk in iter(lambda: stream.read(1024 * 1024), b''):
            hashed.update(chunk)
    return hashed.hexdigest()

for label, directory in zip(('samples', 'official-cases'), sys.argv[1:3]):
    root = Path(directory)
    for path in sorted(root.rglob('*')):
        if path.is_file():
            print(f'{digest(path)}  {label}/{path.relative_to(root).as_posix()}')
print(f'{digest(Path(sys.argv[3]))}  official-stream.ndjson')
PY

result=0
printf 'group\texit_status\n' >"$evidence/test-groups.tsv"
check() {
  local label="$1" status
  shift
  if (cd "$web" && pnpm exec playwright test "$@" --workers=1 --output "$evidence/$label") 2>&1 | tee "$evidence/$label.log"; then
    status=0
  else
    status=$?
    result=1
  fi
  printf '%s\t%s\n' "$label" "$status" >>"$evidence/test-groups.tsv"
}

renew_sessions
if "$targeted"; then
  check targeted-shell e2e/session-context.spec.ts e2e/ui-shell-polish.spec.ts \
    --grep '多标签同步工程项目|侧栏切换零报错|页面右上角帮助入口'
else
  check auth-and-projects e2e/auth-and-projects.spec.ts e2e/session-context.spec.ts e2e/ui-shell-polish.spec.ts
fi
check water-first-slice e2e/slice-north-entrance.spec.ts
if ! "$targeted" && [[ -n "${IS3_E2E_PYTHON:-}" ]]; then
  if ! IS3_TEST_MCP_MANIFEST_URL="$IS3_E2E_API_URL/poc/v1/mcp/manifest" \
       IS3_TEST_MCP_BEARER_TOKEN="$(cat "$IS3_TEST_ASSISTANT_FILE")" \
       "$IS3_E2E_PYTHON" -m pytest -q services/stub-agent-harness/tests/test_draft_harness.py \
       -k test_live_java_gateway_roundtrip 2>&1 | tee "$evidence/mcp-live.log"; then
    result=1
  fi
fi
if "$targeted"; then
  check targeted-scenes e2e/pages-p11-p18.spec.ts \
    --grep 'P16 distinguishes six source|P16 核对三个跨日|P17 picks precise RGB|P17 隧道与区域分别回放|P17 从地图页眉启动'
else
  check tier1 e2e/matrix-96.spec.ts
  check tier2-pages-1-18 e2e/pages-p01-p10.spec.ts e2e/pages-p11-p18.spec.ts
fi

renew_sessions
vehicle_started=true
vehicle up -d "${up_options[@]}" is3-web stub-tongyan-algo
if wait_ready "$IS3_E2E_VEHICLE_API_URL" vehicle; then
  vehicle ps --format json >"$evidence/vehicle-containers.ndjson"
  check tier3-bridge e2e/three-cases-e2e.spec.ts --grep 'Case 1'
else
  vehicle logs --tail 45 is3-base-api >"$evidence/vehicle-startup.log"
  result=1
fi
vehicle down --volumes >>"$evidence/containers.log" 2>&1
vehicle_started=false

renew_sessions
if "$targeted"; then
  if [[ -n "$(find "$evidence/water-first-slice" -name r-w01-verified.json -type f -print -quit)" ]]; then
    check targeted-cases e2e/three-cases-e2e.spec.ts \
      --grep 'Case 2 |Case 3 |Negative 2 |Negative 5 |三案例从原模型'
    check targeted-triage e2e/pages-p19-p24.spec.ts --grep 'P19 verifies both physical sections'
  else
    printf 'Step 12 targeted water integration is blocked by water-first-slice.\n' >&2
  fi
else
  check tier3-energy-water-security e2e/three-cases-e2e.spec.ts --grep-invert 'Case 1'
  check tier2-pages-19-24 e2e/pages-p19-p24.spec.ts
fi
if [[ -n "$expected_platform" ]]; then
  if ! snapshot_images >"$evidence/local-images-after.tsv" ||
      ! cmp -s "$runtime/local-images.tsv" "$evidence/local-images-after.tsv"; then
    printf 'Step 12 could not verify the same ten image bindings after acceptance.\n' >&2
    result=1
  fi
fi
exit "$result"
