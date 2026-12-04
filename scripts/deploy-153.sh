#!/usr/bin/env bash
set -euo pipefail
umask 077

workspace="$(CDPATH='' cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)"
project=is3-poc-platform
target_ip=192.168.2.153
target_root=/opt/is3-poc-platform
site=/etc/nginx/sites-available/is3.ontobase.ai.conf
enabled_site=/etc/nginx/sites-enabled/is3.ontobase.ai.conf
trial_site=/etc/nginx/sites-available/zz-is3-poc-platform-13a.conf
enabled_trial_site=/etc/nginx/sites-enabled/zz-is3-poc-platform-13a.conf
template="$workspace/deploy/nginx/is3.ontobase.ai.13a-restricted.conf"
public_template="$workspace/deploy/nginx/is3.ontobase.ai.13b-public.conf"
public_host=is3.ontobase.ai
compose_file="$workspace/docker-compose.poc.yml"
trial_compose_file="$workspace/deploy/compose.step13a.yml"
trials="$target_root/.step13a"
compose_bin=''
approval=''
public_approval=''
public_samples=''
public_report=''
public_staging=''
public_pending_report=''
step12=''
protected=''
probes=''
trial=''
report=''
operation=''
pending=0

usage() {
  cat <<'EOF'
Usage:
  deploy-153.sh [--check] [--compose-bin PATH]
  deploy-153.sh --apply-13a --approval-ref ID --step12-report FILE \
    --protected-containers FILE --response-probes FILE
  deploy-153.sh --verify-13a --approval-ref ID --trial-dir DIR --trial-report FILE
  deploy-153.sh --trial-op --approval-ref ID --trial-dir DIR --operation NAME
  deploy-153.sh --rollback-13a --approval-ref ID --trial-dir DIR
  deploy-153.sh --apply-13b --approval-ref TRIAL_REF --public-approval-ref PUBLIC_REF \
    --trial-dir DIR --approved-samples FILE
  deploy-153.sh --verify-13b --approval-ref TRIAL_REF --public-approval-ref PUBLIC_REF \
    --trial-dir DIR --public-report FILE
  deploy-153.sh --rollback-13b --approval-ref TRIAL_REF --public-approval-ref PUBLIC_REF --trial-dir DIR

--check is the default and leaves the host, containers and Nginx untouched.
Target operations must be invoked on the authorized test host after the
corresponding approval has been logged. The approval reference records that
approval; the script cannot validate permission from a string.
Pre-stage the verified fixed Compose images and the official case directory.
IS3_OFFICIAL_CASE_DIR can override /opt/is3-poc-platform/official-cases.
The protected-container file has 17 exact existing container names, one per
line. The response-probe file has one or more tab-separated rows with a probe
name, loopback HTTP(S) GET URL, and expected status. Use read-only health
endpoints, with no credentials or query string.
Run browser tests on the development machine or CI over the LAN or an SSH
tunnel using scripts/e2e-verify-trial.sh. Supply its trial JSON to --verify-13a.
--trial-op accepts fixed-api-stop, fixed-api-start, bridge-origin,
scene-state and publication-receipts for that runner.
13B requires the same verified 13A trial and a distinct public approval.
The approved 13B cutover replaces the verified legacy iS3 vhost on 443.
The restricted 13A add-on remains active on 8443.
Use the approved sample declaration with scripts/e2e-online-verify.sh
and supply its successful public JSON report to --verify-13b.
EOF
}

stop() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

local_compose() {
  if [[ -n "$compose_bin" ]]; then
    "$compose_bin" -p "$project" -f "$compose_file" -f "$trial_compose_file" "$@"
  else
    docker compose -p "$project" -f "$compose_file" -f "$trial_compose_file" "$@"
  fi
}

local_preflight() {
  cd "$workspace"
  python3 verify.py
  if [[ -n "$compose_bin" ]]; then
    python3 scripts/check-deploy-guardrails.py --compose-bin "$compose_bin"
  else
    python3 scripts/check-deploy-guardrails.py
  fi
  local_compose config -q
  if command -v nginx >/dev/null && command -v openssl >/dev/null; then
    python3 - "$template" <<'PY'
from pathlib import Path
import subprocess
import sys
import tempfile

with tempfile.TemporaryDirectory(prefix="is3-nginx-13a-") as name:
    directory = Path(name)
    subprocess.run([
        "openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
        "-subj", "/CN=is3.ontobase.ai", "-keyout", str(directory / "privkey.pem"),
        "-out", str(directory / "fullchain.pem"),
    ], check=True, capture_output=True)
    config = Path(sys.argv[1]).read_text().replace(
        "/etc/letsencrypt/live/is3.ontobase.ai/", f"{directory}/")
    (directory / "site.conf").write_text(config)
    kinds = ("client_body", "proxy", "fastcgi", "uwsgi", "scgi")
    temp_paths = "".join(f'{kind}_temp_path "{directory}/{kind}";\n' for kind in kinds)
    (directory / "nginx.conf").write_text(
        f'error_log stderr;\npid "{directory}/nginx.pid";\nevents {{}}\n'
        f'http {{ access_log off;\n{temp_paths} include "{directory}/site.conf"; }}\n')
    subprocess.run(["nginx", "-p", f"{directory}/", "-c", str(directory / "nginx.conf"), "-t"], check=True)
PY
  else
    printf '%s\n' 'SKIP local nginx -t: nginx and openssl are both required. Static ACL checks completed.'
  fi
  printf '%s\n' 'PASS Step 13A local preflight. Server-side checks require separate authorization.'
}

docker_host() { docker --host unix:///var/run/docker.sock "$@"; }

target_compose() {
  docker_host compose -p "$project" -f "$compose_file" -f "$trial_compose_file" "$@"
}

# This function runs before any target state is read or changed.
require_authorized_target() {
  [[ "$approval" =~ ^[A-Za-z0-9][A-Za-z0-9._-]{0,79}$ ]] || stop 'An explicit 13A approval reference is required.'
  [[ "$workspace" == "$target_root" && "$EUID" == 0 && "$(uname -s)" == Linux ]] ||
    stop 'Target operations require root on the authorized Linux host from /opt/is3-poc-platform.'
  ip -4 -o address show | awk -v expected="$target_ip" '{ sub(/\/.*/, "", $4); if ($4 == expected) found=1 } END { exit !found }' ||
    stop 'The designated IPv4 address is not assigned to this host.'
  for tool in docker nginx systemctl flock curl python3; do command -v "$tool" >/dev/null || stop "Required target tool missing: $tool"; done
  [[ -S /var/run/docker.sock ]] || stop 'The local Docker socket is required.'
  [[ ! -L "$trials" ]] || stop 'The trial evidence directory cannot be a symbolic link.'
  cd "$workspace"
  mkdir -p -- "$trials"
  exec 9>"$trials/.lock"
  flock -n 9 || stop 'Another iS3 trial command is active.'
  # Hold the fixed project to the contract regardless of a developer's shell.
  export IS3_SITE=fixed IS3_MODE=sandbox IS3_AUTH_COOKIE_SECURE=true
  export DATA_BACKEND_MODE=edge_pg_stub S3_ENDPOINT=http://stub-s3-seaweed:8333
  export PRO_ALGO_URL=http://stub-tongyan-algo:8081/mock/pro/v1 AGENT_PLATFORM_URL=http://stub-agent-harness:8083
  export SUITGP_BASE_URL='' IS3_ASSETS_BUCKET=''
  export IS3_WEB_BIND=127.0.0.1:28380:80 IS3_API_BIND=127.0.0.1:28381:8080
  export IS3_IOT_BIND=127.0.0.1:28382:8082 IS3_HARNESS_BIND=127.0.0.1:28383:8083
  export IS3_ALGO_BIND=127.0.0.1:28384:8081 IS3_CPP_BIND=127.0.0.1:28390:9100
}

valid_file() { [[ -n "${1:-}" && -f "$1" && -s "$1" && ! -L "$1" ]]; }

validate_inputs() {
  valid_file "$step12" || stop 'Provide the successful Step 12 acceptance report.'
  valid_file "$protected" || stop 'Provide the protected-container list.'
  valid_file "$probes" || stop 'Provide the response-probe list.'
  python3 - "$protected" "$probes" <<'PY'
import re
import sys
from pathlib import Path

names = Path(sys.argv[1]).read_text().splitlines()
name = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")
if len(names) != 17 or len(set(names)) != 17 or any(not name.fullmatch(value) for value in names):
    raise SystemExit("Require exactly 17 unique container names.")
labels = set()
for row in Path(sys.argv[2]).read_text().splitlines():
    fields = row.split("\t")
    if len(fields) != 3:
        raise SystemExit("Each probe requires a name, URL and status separated by tabs.")
    label, url, status = fields
    if not name.fullmatch(label) or label in labels:
        raise SystemExit("Probe names must be valid and unique.")
    if not re.fullmatch(r"https?://(?:127\.0\.0\.1|\[::1\])(?::[1-9][0-9]{0,4})?/[A-Za-z0-9._/%~-]*", url):
        raise SystemExit("Probes must use credential-free loopback URLs without query strings.")
    if not re.fullmatch(r"[1-5][0-9]{2}", status):
        raise SystemExit("Each probe requires an expected HTTP status.")
    labels.add(label)
if not labels:
    raise SystemExit("Provide at least one response probe.")
PY
}

validate_runtime_config() {
  target_compose config --format json | python3 -c '
import base64, binascii, json, sys
from pathlib import Path

services = json.load(sys.stdin)["services"]
api = services["is3-base-api"]
env = api["environment"]
try:
    key = base64.b64decode(env.get("IS3_SESSION_SIGNING_KEY_BASE64", ""), validate=True)
except (binascii.Error, ValueError):
    key = b""
if len(key) < 32:
    sys.exit("Configure a trial signing key containing at least 32 Base64-encoded bytes.")
if not env.get("IS3_PRO_WORKER_TOKEN"):
    sys.exit("Configure the trial professional-worker token.")
if env.get("SPRING_DATASOURCE_PASSWORD") in (None, "", "is3_poc_dev_only"):
    sys.exit("Configure a trial-specific database password.")
official = next((mount for mount in api["volumes"] if mount["target"] == "/official-cases"), {})
if official.get("type") != "bind" or not official.get("read_only"):
    sys.exit("The official case directory must be a read-only bind mount.")
if not (Path(official["source"]) / "DATASET_MANIFEST.json").is_file():
    sys.exit("The official case directory is missing DATASET_MANIFEST.json.")
'
}

trial_query() {
  target_compose exec -T -e 'PGOPTIONS=-c default_transaction_read_only=on' stub-data-pg \
    psql -XqAt -v ON_ERROR_STOP=1 -U is3 -d is3_poc -c "$1"
}

wait_for_trial_api() {
  local checks=0 ready
  while (( checks < 60 )); do
    if curl --fail --silent --noproxy '*' --max-time 2 \
      --output /dev/null http://127.0.0.1:28381/actuator/health; then
      ready="$(trial_query "SELECT count(*) FROM asset_version WHERE version='1' AND storage_key LIKE 'official:%' AND ((project_id='PRJ-BRIDGE' AND asset_id IN ('BRIDGE-FBX','BRIDGE-CRACK-FBX','BRIDGE-CRACK-XLSX')) OR (project_id='PRJ-SIPING' AND asset_id IN ('BUILDINGS-FBX','BUILDINGS-XLSX','BUILDINGS-ANNUAL-XLSX')))" 2>/dev/null)" || ready=''
      [[ "$ready" == 6 ]] && return 0
    fi
    checks=$((checks + 1))
    sleep 2
  done
  stop 'The fixed API and six official case assets did not become ready.'
}

snapshot() {
  local phase="$1" name label url expected result
  : > "$trial/$phase.containers.tsv"
  while IFS= read -r name || [[ -n "$name" ]]; do
    docker_host container inspect --format \
      '{{.Name}}{{"\t"}}{{.Id}}{{"\t"}}{{.State.Status}}{{"\t"}}{{with index .State "Health"}}{{.Status}}{{else}}none{{end}}{{"\t"}}{{.RestartCount}}{{"\t"}}{{.State.StartedAt}}{{"\t"}}{{with index .Config "Labels"}}{{index . "com.docker.compose.project"}}{{end}}' \
      -- "$name" >> "$trial/$phase.containers.tsv"
  done < "$trial/protected.list"
  awk -F '\t' -v project="$project" '
    NF < 6 || $7 == project { bad=1 }
    END { exit (bad || NR != 17) }
  ' "$trial/$phase.containers.tsv" || stop 'The protected baseline must contain 17 existing, non-iS3 containers.'
  : > "$trial/$phase.responses.tsv"
  while IFS=$'\t' read -r label url expected || [[ -n "$label" ]]; do
    result="$(curl --silent --show-error --noproxy '*' --max-time 8 --output /dev/null \
      --write-out '%{http_code}\t%{time_total}' -- "$url")"
    printf '%s\t%s\n' "$label" "$result" >> "$trial/$phase.responses.tsv"
    [[ "${result%%$'\t'*}" == "$expected" ]] || stop "Protected response check failed: $label."
  done < "$trial/probes.tsv"
}

compare_snapshot() {
  local phase="$1"
  cmp -s "$trial/before.containers.tsv" "$trial/$phase.containers.tsv" ||
    stop "A protected container changed identity, health, run state or restart count; see $trial."
  awk -F '\t' 'FNR==NR { before[$1]=$3; next }
    { printf "%s\t%s\t%s\t%+.6f\n", $1, before[$1], $3, $3-before[$1] }
  ' "$trial/before.responses.tsv" "$trial/$phase.responses.tsv" > "$trial/$phase.latency-delta.tsv"
}

write_site() {
  local source="$1" staging
  staging="$(mktemp "${site}.is3.XXXXXX")"
  if ! install -m 0644 -- "$source" "$staging" || ! mv -f -- "$staging" "$site"; then
    rm -f -- "$staging"
    return 1
  fi
}

legacy_site_path_matches() {
  [[ -f "$site" && ! -L "$site" && -L "$enabled_site" && "$(readlink -f -- "$enabled_site")" == "$site" ]]
}

trial_site_unoccupied() {
  [[ ! -e "$trial_site" && ! -L "$trial_site" && ! -e "$enabled_trial_site" && ! -L "$enabled_trial_site" ]]
}

trial_config_matches() {
  valid_file "$trial_site" && valid_file "$trial/nginx.trial.conf" && cmp -s "$trial/nginx.trial.conf" "$trial_site"
}

trial_link_matches() {
  [[ -L "$enabled_trial_site" && "$(readlink -- "$enabled_trial_site")" == "$trial_site" ]]
}

install_trial_site() {
  local staging
  staging="$(mktemp "${trial_site}.is3.XXXXXX")"
  if ! install -m 0644 -- "$trial/nginx.trial.conf" "$staging" || ! ln -T -- "$staging" "$trial_site"; then
    rm -f -- "$staging"
    return 1
  fi
  : > "$trial/site-changed"
  rm -f -- "$staging"
  ln -sT -- "$trial_site" "$enabled_trial_site" || return 1
  : > "$trial/site-enabled"
}

rollback_resources() {
  local failed=0
  if [[ -f "$trial/site-changed" ]]; then
    if { [[ -e "$trial_site" || -L "$trial_site" ]] && ! trial_config_matches; } ||
       { [[ -f "$trial/site-enabled" && ( -e "$enabled_trial_site" || -L "$enabled_trial_site" ) ]] && ! trial_link_matches; }; then
      printf '%s\n' 'The iS3 trial add-on changed outside this trial; preserve it for manual review.' >&2
      failed=1
    else
      if [[ -f "$trial/site-enabled" ]] && ! rm -f -- "$enabled_trial_site"; then
        failed=1
      elif rm -f -- "$trial_site" && nginx -t && systemctl reload nginx; then
        rm -f -- "$trial/site-changed" "$trial/site-enabled"
      else
        failed=1
      fi
    fi
  fi
  if [[ -f "$trial/stack-started" ]]; then
    if target_compose down; then
      rm -f -- "$trial/stack-started" "$trial/browser-api-stopped"
    else
      failed=1
    fi
  fi
  return "$failed"
}

on_exit() {
  local status=$?
  trap - EXIT
  if (( status != 0 && pending == 1 )); then
    if ! rollback_resources; then printf 'Inspect remaining iS3 rollback markers at %s\n' "$trial" >&2; fi
  fi
  exit "$status"
}

start_trial() {
  validate_inputs
  legacy_site_path_matches ||
    stop 'The existing iS3 Nginx site or its enabled link does not match the approved path.'
  trial_site_unoccupied || stop 'An iS3 Nginx 13A add-on path is already occupied.'
  systemctl is-active --quiet nginx
  nginx -t
  python3 verify.py
  python3 scripts/check-deploy-guardrails.py
  target_compose config -q
  validate_runtime_config
  [[ -z "$(docker_host ps -aq --filter "label=com.docker.compose.project=$project")" ]] ||
    stop 'The fixed iS3 Compose project already has containers; review the prior trial before replacing it.'
  local image image_ids installed_image status platform nginx_test attempt
  platform="$(docker_host info --format '{{.OSType}}/{{.Architecture}}')"
  case "$platform" in
    linux/x86_64) platform=linux/amd64 ;;
    linux/aarch64) platform=linux/arm64 ;;
  esac
  image_ids="$(target_compose config --images)"
  [[ "$(printf '%s\n' "$image_ids" | sort -u | wc -l | tr -d ' ')" == 10 ]] || stop 'Expected ten pre-staged fixed-stack images.'
  trial="$(mktemp -d "$trials/trial.XXXXXXXX")"
  printf '%s\n' "$approval" > "$trial/approval.ref"
  while IFS= read -r image; do
    installed_image="$(docker_host image inspect --platform "$platform" --format '{{.Id}} {{.Os}}/{{.Architecture}}' -- "$image")" ||
      stop "Missing pre-staged image: $image. Build and import it from the development machine or CI."
    [[ "${installed_image##* }" == "$platform" ]] || stop "Image platform does not match the target: $image."
    printf '%s\t%s\t%s\n' "$image" "${installed_image% *}" "$platform" >> "$trial/images.tsv"
  done <<< "$image_ids"
  cp -- "$step12" "$trial/step12-report"
  cp -- "$protected" "$trial/protected.list"
  cp -- "$probes" "$trial/probes.tsv"
  cp -p -- "$site" "$trial/nginx.before.conf"
  cp -- "$template" "$trial/nginx.trial.conf"
  snapshot before
  pending=1
  : > "$trial/stack-started"
  target_compose up -d --no-build --pull never --wait --wait-timeout 180
  wait_for_trial_api
  legacy_site_path_matches && cmp -s "$trial/nginx.before.conf" "$site" ||
    stop 'The existing iS3 site changed during trial preflight.'
  trial_site_unoccupied || stop 'An iS3 Nginx 13A add-on path became occupied during preflight.'
  install_trial_site
  if ! nginx_test="$(nginx -t 2>&1)"; then stop "$nginx_test"; fi
  printf '%s\n' "$nginx_test"
  [[ "$nginx_test" != *"conflicting server name \"$public_host\" on "*":8443, ignored"* ]] ||
    stop 'An existing iS3 virtual host already claims port 8443.'
  systemctl reload nginx
  # A successful reload sends the signal before the new TLS workers are ready.
  for ((attempt=0; attempt<15; attempt++)); do
    if status="$(curl --silent --noproxy '*' --max-time 2 --output /dev/null --write-out '%{http_code}' \
      --resolve is3.ontobase.ai:8443:127.0.0.1 https://is3.ontobase.ai:8443/)" && [[ "$status" == 200 ]]; then break; fi
    sleep 1
  done
  [[ "$status" == 200 ]] || stop 'The restricted HTTPS site did not return 200 to the loopback probe.'
  snapshot started
  compare_snapshot started
  require_trial_site
  pending=0
  printf 'Restricted trial started. Run the three cases from the development machine/CI; trial evidence: %s\n' "$trial"
}

open_trial() {
  [[ "$trial" =~ ^/opt/is3-poc-platform/\.step13a/trial\.[A-Za-z0-9]{8}$ && -d "$trial" && ! -L "$trial" ]] ||
    stop 'Trial evidence must be a directory created by this script inside the iS3 deployment root.'
  valid_file "$trial/approval.ref" && [[ "$(cat -- "$trial/approval.ref")" == "$approval" ]] ||
    stop 'The approval reference does not match this trial.'
}

require_live_trial() {
  [[ -f "$trial/stack-started" && -f "$trial/site-changed" ]] || stop 'This trial is not active.'
}

require_restricted_trial() {
  [[ ! -e "$trial/13b/site-changed" ]] || stop 'Use the separately authorized 13B commands while the public release is active.'
}

require_trial_site() {
  legacy_site_path_matches && cmp -s "$trial/nginx.before.conf" "$site" ||
    stop 'The existing iS3 site or its enabled link changed during the trial.'
  [[ -f "$trial/site-enabled" ]] && trial_config_matches && trial_link_matches ||
    stop 'The enabled iS3 trial add-on must match the staged restricted 13A configuration.'
}

run_trial_operation() {
  require_live_trial
  case "$operation" in
    fixed-api-stop)
      : > "$trial/browser-api-stopped"
      target_compose stop is3-base-api >&2
      ;;
    fixed-api-start)
      target_compose start is3-base-api >&2
      wait_for_trial_api
      rm -f -- "$trial/browser-api-stopped"
      ;;
    bridge-origin)
      trial_query "SELECT origin_node FROM business_run WHERE project_id='PRJ-BRIDGE' AND run_id='CAR-R-B01' AND sync_batch_id='SYNC-01'"
      ;;
    scene-state)
      trial_query "SELECT state FROM config_version WHERE project_id='PRJ-SHATIN' AND config_id='SC-W' AND version='1' AND kind='scene'"
      ;;
    publication-receipts)
      trial_query "SELECT receipt_id || ':' || stage || ':' || coalesce(evidence_id, '') FROM terminal_receipt WHERE project_id='PRJ-SHATIN' AND publication_id='PUB-01' AND receipt_id IN ('ACK-01','ACK-02') ORDER BY receipt_id"
      ;;
    *) stop 'Unknown trial operation.' ;;
  esac
}

validate_trial_report() {
  python3 - "$report" "${trial##*/}" "$approval" <<'PY'
import json
import math
from pathlib import Path
import sys
from urllib.parse import urlsplit

try:
    report = json.loads(Path(sys.argv[1]).read_text())
    origin = urlsplit(report["origin"])
    expected = (
        "North entrance joins the registry",
        "Case 1 verifies official bridge inputs",
        "Case 2 verifies official energy workbooks",
        "Case 3 · Sha Tin gauges",
    )
    results = report["testResults"]
    good = (
        report["phase"] == "13A" and report["trialId"] == sys.argv[2]
        and report["approvalRef"] == sys.argv[3]
        and origin.scheme in {"http", "https"} and origin.hostname in {"127.0.0.1", "::1"}
        and origin.port != 0 and origin.username is None
        and origin.path in {"", "/"} and not origin.query and not origin.fragment
        and len(results) == len(expected)
        and all(row["title"].startswith(prefix) and row["status"] == "passed"
                and type(row["durationMs"]) in {int, float} and math.isfinite(row["durationMs"]) and row["durationMs"] >= 0
                for row, prefix in zip(results, expected))
    )
except (OSError, ValueError, KeyError, TypeError, AttributeError, OverflowError):
    good = False
if not good:
    sys.exit("The 13A report must match the trial and show four successful browser tests.")
PY
}

verify_live_evidence() {
  wait_for_trial_api
  [[ "$(operation=bridge-origin run_trial_operation)" == CAR-01 ]] ||
    stop 'The fixed trial is missing the accepted bridge synchronization.'
  [[ "$(operation=scene-state run_trial_operation)" == published ]] ||
    stop 'The fixed trial is missing the published Sha Tin scene.'
  [[ "$(operation=publication-receipts run_trial_operation)" == $'ACK-01:delivered:\nACK-02:displayed:PROOF' ]] ||
    stop 'The fixed trial is missing the two warning receipt records.'
}

require_public_approval() {
  [[ "$public_approval" =~ ^[A-Za-z0-9][A-Za-z0-9._-]{0,79}$ && "$public_approval" != "$approval" ]] ||
    stop 'Provide a separate 13B public release approval reference.'
}

require_verified_trial() {
  local report="$trial/13a-report" step12="$trial/step12-report" protected="$trial/protected.list" probes="$trial/probes.tsv"
  local phase
  require_live_trial
  [[ ! -e "$trial/browser-api-stopped" ]] || stop 'Restore the fixed API before promoting this trial.'
  valid_file "$report" || stop 'Complete and verify the 13A trial before applying 13B.'
  validate_inputs
  validate_trial_report
  for phase in before verified; do
    valid_file "$trial/$phase.containers.tsv" && valid_file "$trial/$phase.responses.tsv" ||
      stop "The 13A $phase baseline is missing."
  done
  valid_file "$trial/verified.latency-delta.tsv" || stop 'The 13A latency comparison is missing.'
  cmp -s "$trial/before.containers.tsv" "$trial/verified.containers.tsv" ||
    stop 'The recorded 13A baseline changed.'
}

validate_public_proof() {
  python3 - "$1" "$2" "$public_report" "${trial##*/}" "$approval" "$public_approval" "$public_host" <<'PY'
import json
from pathlib import Path
import re
import runpy
import sys

mode, sample_path, report_path, trial_id, trial_approval, public_approval, host = sys.argv[1:]

def require(condition):
    if not condition:
        raise ValueError

try:
    samples = json.loads(Path(sample_path).read_text())
    ids = ("runId", "resultId", "sceneId", "sceneVersion", "assetId", "assetVersion")
    require(samples.keys() == {*ids, "assetBytes", "assetSha256"})
    require(all(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._~-]{0,127}", samples[key]) for key in ids))
    require(type(samples["assetBytes"]) is int and samples["assetBytes"] > 0)
    require(re.fullmatch(r"[a-f0-9]{64}", samples["assetSha256"]))

    if mode == "report":
        proof = json.loads(Path(report_path).read_text())
        require(proof["phase"] == "13B" and proof["mode"] == "live")
        require(proof["trialId"] == trial_id and proof["trialApprovalRef"] == trial_approval
                and proof["publicApprovalRef"] == public_approval and proof["publicDomain"] == f"https://{host}")
        require(proof["samples"] == samples)
        verification = runpy.run_path("scripts/verify-public-release.py")
        groups = verification["verification_plan"](verification["load_json"]("agent-tasks.json"))
        blocked_count = sum(len(requests) for _, requests in groups)
        ports = proof["ports"]
        require(len(ports) == 1 and ports[0]["port"] == verification["TLS_PORT"])
        alternate = proof["alternatePort"]
        require(alternate["port"] == verification["RESTRICTED_TRIAL_PORT"]
                and alternate["status"] in (200, *verification["DENIED_CODES"]))
        require(all(type(alternate["negative"][key]) is int and alternate["negative"][key] == blocked_count
                    for key in ("passed", "total")))
        for row in ports:
            require(type(row["port"]) is int)
            require(row["shell"]["passed"] is True and type(row["shell"]["assets"]) is int
                    and row["shell"]["assets"] >= 2)
            for name, expected in (("positive", 4), ("anonymous", 4), ("negative", blocked_count)):
                count = row[name]
                require(all(type(count[key]) is int and count[key] == expected for key in ("passed", "total")))
except (OSError, ValueError, KeyError, TypeError, AttributeError):
    if mode == "samples":
        sys.exit("Provide the independently approved 13B sample declaration.")
    sys.exit("The live 13B report must match the approvals, trial, samples, public 443 and 8443 deny checks.")
PY
}

require_public_release_record() {
  local release="$trial/13b"
  [[ -d "$release" && ! -L "$release" ]] || stop 'This trial has no 13B release record.'
  valid_file "$release/approval.ref" && [[ "$(cat -- "$release/approval.ref")" == "$public_approval" ]] ||
    stop 'The 13B approval reference does not match this trial.'
}

probe_https_status() {
  local address="$1" port="$2" path="$3"
  shift 3
  curl --silent --show-error --noproxy '*' --max-time 8 --output /dev/null --write-out '%{http_code}' \
    --interface "$address" --resolve "$public_host:$port:$address" "$@" "https://$public_host:$port$path"
}

probe_release_routes() {
  local detail=/poc/v1/publications/PUB-01/versions/1/details
  local public_login public_detail lan_login lan_detail trial_login
  trial_config_matches && trial_link_matches ||
    stop 'The restricted 8443 add-on no longer matches the verified trial.'
  public_login="$(probe_https_status 127.0.0.1 443 /login)" || return 1
  public_detail="$(probe_https_status 127.0.0.1 443 "$detail" --header "X-Forwarded-For: $target_ip")" || return 1
  lan_login="$(probe_https_status "$target_ip" 443 /login)" || return 1
  lan_detail="$(probe_https_status "$target_ip" 443 "$detail")" || return 1
  trial_login="$(probe_https_status 127.0.0.1 8443 /login)" || return 1
  printf 'public-443\t%s\t%s\nlan-443\t%s\t%s\nrestricted-8443\t%s\n' \
    "$public_login" "$public_detail" "$lan_login" "$lan_detail" "$trial_login"
  [[ "$public_login:$public_detail:$lan_login:$lan_detail:$trial_login" == 200:401:200:401:200 ]]
}

wait_for_release_routes() {
  local report="$1" attempt
  # reload 异步启动新 worker，切换探针可能短暂取得旧站响应。
  for ((attempt=0; attempt<12; attempt++)); do
    if probe_release_routes > "$report"; then return; fi
    sleep 1
  done
  stop "公网、内网或受限试用入口的 TLS 验证未通过，请查看 $report。"
}

public_template_digest() {
  python3 -c 'import hashlib, pathlib, sys; print(hashlib.sha256(pathlib.Path(sys.argv[1]).read_bytes()).hexdigest())' "$1"
}

rollback_public_release() {
  local release="$trial/13b" failed=0
  [[ -f "$release/site-changed" ]] || return 0
  if [[ ! -f "$site" || -L "$site" ]] ||
     { ! cmp -s "$release/nginx.public.conf" "$site" && ! cmp -s "$release/nginx.before.conf" "$site"; }; then
    printf '%s\n' 'The iS3 vhost changed outside this release. Preserve that file for review.' >&2
    failed=1
  elif ! (write_site "$release/nginx.before.conf" && nginx -t && systemctl reload nginx); then
    failed=1
  fi
  if (( failed == 0 )); then rm -f -- "$release/site-changed"; fi
  return "$failed"
}

on_public_exit() {
  local status=$?
  trap - EXIT
  if [[ -n "$public_pending_report" ]]; then rm -f -- "$public_pending_report" || true; fi
  if [[ -n "$public_staging" && -d "$public_staging" ]]; then
    rm -f -- "$public_staging/"{approval.ref,approved-samples.json,nginx.before.conf,nginx.public.conf}
    rmdir -- "$public_staging" || true
  fi
  if (( status != 0 && pending == 1 )); then
    if ! rollback_public_release; then printf 'Inspect remaining iS3 13B rollback markers at %s/13b\n' "$trial" >&2; fi
  fi
  exit "$status"
}

start_public_release() {
  local template_digest nginx_test
  require_verified_trial
  valid_file "$trial/nginx.before.conf" || stop 'The original iS3 Nginx site backup is missing.'
  require_trial_site
  [[ ! -e "$trial/13b" && ! -L "$trial/13b" ]] || stop 'This trial already has a 13B release record.'
  valid_file "$public_samples" || stop 'Provide the approved sample declaration for 13B.'
  validate_public_proof samples "$public_samples"
  template_digest="$(public_template_digest "$public_template")"
  python3 verify.py
  python3 scripts/check-deploy-guardrails.py
  target_compose config -q
  systemctl is-active --quiet nginx
  nginx -t
  verify_live_evidence
  snapshot 13b-before
  compare_snapshot 13b-before

  public_staging="$(mktemp -d "$trial/.13b.XXXXXXXX")"
  printf '%s\n' "$public_approval" > "$public_staging/approval.ref"
  cp -- "$public_samples" "$public_staging/approved-samples.json"
  cp -p -- "$site" "$public_staging/nginx.before.conf"
  cp -- "$public_template" "$public_staging/nginx.public.conf"
  validate_public_proof samples "$public_staging/approved-samples.json"
  [[ "$(public_template_digest "$public_staging/nginx.public.conf")" == "$template_digest" ]] ||
    stop 'The public template changed during preflight. Re-run the authorized preflight.'
  require_trial_site
  cmp -s "$trial/nginx.before.conf" "$public_staging/nginx.before.conf" ||
    stop 'The verified legacy iS3 site changed during preflight.'
  mv -- "$public_staging" "$trial/13b"
  public_staging=''

  pending=1
  : > "$trial/13b/site-changed"
  write_site "$trial/13b/nginx.public.conf"
  if ! nginx_test="$(nginx -t 2>&1)"; then stop "$nginx_test"; fi
  printf '%s\n' "$nginx_test"
  [[ "$nginx_test" != *"conflicting server name \"$public_host\""* ]] ||
    stop 'Another vhost claims the iS3 domain. Restoring the legacy vhost.'
  systemctl reload nginx
  wait_for_release_routes "$trial/13b/routes-started.tsv"
  snapshot 13b-started
  compare_snapshot 13b-started
  pending=0
  printf 'Public configuration applied. Run the approved online acceptance and verify 13B: %s/13b\n' "$trial"
}

verify_public_release() {
  valid_file "$public_report" || stop 'Provide the successful live 13B acceptance report.'
  valid_file "$trial/13b/approved-samples.json" || stop 'The approved sample declaration is missing from this release.'
  public_pending_report="$(mktemp "$trial/13b/.report.XXXXXXXX")"
  cp -- "$public_report" "$public_pending_report"
  public_report="$public_pending_report" validate_public_proof report "$trial/13b/approved-samples.json"
  require_live_trial
  [[ -f "$site" && ! -L "$site" && -L "$enabled_site" && "$(readlink -f -- "$enabled_site")" == "$site" ]] ||
    stop 'The enabled iS3 Nginx site does not match the approved path.'
  cmp -s "$trial/13b/nginx.public.conf" "$site" || stop 'The iS3 site no longer matches the staged 13B configuration.'
  nginx -t
  wait_for_release_routes "$trial/13b/routes-verified.tsv"
  snapshot 13b-verified
  compare_snapshot 13b-verified
  mv -- "$public_pending_report" "$trial/13b/report.json"
  public_pending_report=''
  pending=0
  printf 'Step 13B public acceptance saved to %s/13b\n' "$trial"
}

action="${1:---check}"
if (( $# > 0 )); then shift; fi
case "$action" in
  --help|-h) usage; exit 0 ;;
  --check|--apply-13a|--verify-13a|--rollback-13a|--trial-op|--apply-13b|--verify-13b|--rollback-13b) ;;
  *) usage >&2; exit 2 ;;
esac
while (( $# )); do
  (( $# >= 2 )) || stop "Missing value for $1."
  case "$1" in
    --compose-bin) [[ "$action" == --check ]] || stop '--compose-bin is available only for local preflight.'; compose_bin="$2" ;;
    --approval-ref) approval="$2" ;;
    --public-approval-ref) public_approval="$2" ;;
    --approved-samples) public_samples="$2" ;;
    --public-report) public_report="$2" ;;
    --step12-report) step12="$2" ;;
    --protected-containers) protected="$2" ;;
    --response-probes) probes="$2" ;;
    --trial-dir) trial="$2" ;;
    --trial-report) report="$2" ;;
    --operation) operation="$2" ;;
    *) stop "Unknown option: $1." ;;
  esac
  shift 2
done

case "$action" in
  --check) local_preflight ;;
  --apply-13a)
    require_authorized_target
    trap on_exit EXIT
    trap 'exit 130' INT
    trap 'exit 143' TERM
    start_trial
    ;;
  --verify-13a)
    require_authorized_target
    open_trial
    require_restricted_trial
    valid_file "$report" || stop 'Provide the successful three-case LAN/tunnel trial report.'
    require_live_trial
    require_trial_site
    [[ ! -f "$trial/browser-api-stopped" ]] || stop 'Restore the fixed API with the trial driver before verification.'
    validate_trial_report
    trap on_exit EXIT
    trap 'exit 130' INT
    trap 'exit 143' TERM
    pending=1
    verify_live_evidence
    snapshot verified
    compare_snapshot verified
    require_trial_site
    cp -- "$report" "$trial/13a-report"
    pending=0
    printf 'Step 13A trial evidence saved to %s\n' "$trial"
    ;;
  --trial-op)
    require_authorized_target
    open_trial
    require_restricted_trial
    require_trial_site
    run_trial_operation
    ;;
  --rollback-13a)
    require_authorized_target
    open_trial
    require_restricted_trial
    rollback_resources || stop "An iS3 rollback step failed; review $trial."
    printf 'iS3 trial rollback complete. Evidence remains in %s\n' "$trial"
    ;;
  --apply-13b|--verify-13b|--rollback-13b)
    require_public_approval
    require_authorized_target
    open_trial
    trap on_public_exit EXIT
    trap 'exit 130' INT
    trap 'exit 143' TERM
    case "$action" in
      --apply-13b) start_public_release ;;
      --verify-13b)
        require_public_release_record
        [[ -f "$trial/13b/site-changed" ]] || stop 'This 13B release is not active.'
        pending=1
        verify_public_release
        ;;
      --rollback-13b)
        require_public_release_record
        rollback_public_release || stop "An iS3 public rollback step failed; review $trial/13b."
        printf 'iS3 public rollback complete. Evidence remains in %s/13b\n' "$trial"
        ;;
    esac
    ;;
esac
