#!/usr/bin/env bash
set -Eeuo pipefail
umask 077

target=${1:?缺少一次性验收目录}
repo=$(cd -- "$(dirname -- "$0")/../.." && pwd)
revision=$(git -C "$repo" rev-parse HEAD)
short=${revision:0:12}
project="is3-production-ci-$short"
mkdir -p "$target/backups" "$target/tls"
chmod 700 "$target"
target=$(realpath "$target")
environment="$target/runtime.env"
cat > "$environment" <<EOF
IS3_BOOTSTRAP_ADMIN_USERNAME=is3-verification-admin
IS3_BOOTSTRAP_ADMIN_PASSWORD=Qa$(openssl rand -hex 16)
POSTGRES_PASSWORD=$(openssl rand -hex 24)
IS3_SESSION_SIGNING_KEY_BASE64=$(openssl rand -base64 36)
IS3_ANALYSIS_WORKER_TOKEN=$(openssl rand -hex 24)
IS3_SPATIAL_WORKER_TOKEN=$(openssl rand -hex 24)
AWS_ACCESS_KEY_ID=IS3QA$(openssl rand -hex 12)
AWS_SECRET_ACCESS_KEY=$(openssl rand -hex 32)
IS3_RELEASE_REVISION=$revision
IS3_API_IMAGE=is3-platform-api:$short
IS3_WEB_IMAGE=is3-platform-web:$short
IS3_POSTGRES_IMAGE=is3-postgres:$short
IS3_ANALYSIS_IMAGE=is3-analysis-worker:$short
IS3_SPATIAL_IMAGE=is3-spatial-worker:$short
IS3_IOT_FLOW_IMAGE=is3-iot-flow:$short
IS3_IOT_GATEWAY_IMAGE=is3-iot-gateway:$short
IS3_ARCHIVE_IMAGE=is3-s3-archive:$short
IS3_BACKUP_DIR=$target/backups
EOF
compose=(docker compose --project-directory "$repo" --env-file "$environment" -p "$project" -f "$repo/docker-compose.prod.yml")
"${compose[@]}" --profile maintenance build
(cd "$repo" && bash deploy/production/ci-integration.sh "$target" "$project")
"${compose[@]}" up -d --no-build --wait --wait-timeout 240
"${compose[@]}" ps

openssl req -x509 -newkey rsa:2048 -nodes -days 2 -keyout "$target/tls/key.pem" -out "$target/tls/cert.pem" \
  -subj /CN=127.0.0.1 -addext 'subjectAltName=IP:127.0.0.1' >/dev/null 2>&1
cat > "$target/tls/site.conf" <<'EOF'
server {
    listen 127.0.0.1:28379 ssl;
    ssl_certificate /qa/cert.pem;
    ssl_certificate_key /qa/key.pem;
    client_max_body_size 200m;
    location / {
        proxy_buffering off;
        proxy_read_timeout 120s;
        proxy_set_header Host $http_host;
        proxy_set_header X-Forwarded-Proto https;
        proxy_pass http://127.0.0.1:28380;
    }
}
EOF
docker run -d --name "$project-tls" --network host --cpus .10 --memory 96m \
  -v "$target/tls:/qa:ro" -v "$target/tls/site.conf:/etc/nginx/conf.d/default.conf:ro" \
  "is3-platform-web:$short" >/dev/null
trap 'docker stop "$project-tls" >/dev/null' EXIT
curl -kfsS --max-time 8 --retry 3 --retry-connrefused https://127.0.0.1:28379/ -o /dev/null

source "$environment"
export IS3_E2E_ADMIN_USERNAME="$IS3_BOOTSTRAP_ADMIN_USERNAME" IS3_E2E_ADMIN_PASSWORD="$IS3_BOOTSTRAP_ADMIN_PASSWORD"
export IS3_E2E_ADMIN_PROJECT=PRJ-WORKSPACE
export IS3_WEB_URL=https://127.0.0.1:28379 IS3_E2E_LOCAL_TLS=1 IS3_E2E_CHROMIUM=1 IS3_R5_FRESH=1 IS3_R4_ACCEPTANCE=1
(
  cd "$repo/services/is3-web"
  pnpm exec playwright install --with-deps chromium
  pnpm exec playwright test e2e/r5-production.spec.ts e2e/r2-business-data.spec.ts e2e/r2-spatial-workflow.spec.ts \
    e2e/r4-analysis-assistant.spec.ts --workers=1
)
bash "$repo/deploy/production/backup.sh" "$environment" "$target/backups" "$project"
mapfile -t snapshots < <(find "$target/backups" -maxdepth 1 -type d -name '20??????T??????Z')
[[ "${#snapshots[@]}" = 1 ]]
bash "$repo/deploy/production/restore-drill.sh" "$environment" "${snapshots[0]}" "is3-restore-ci-$short"
