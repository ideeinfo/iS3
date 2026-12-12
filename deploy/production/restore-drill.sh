#!/usr/bin/env bash
set -Eeuo pipefail
umask 077

environment=${1:?缺少恢复环境文件}
backup=$(realpath "${2:?缺少备份快照目录}")
project=${3:?缺少演练 Compose 项目名}
scripts=$(cd -- "$(dirname -- "$0")" && pwd)
repo=$(cd -- "$scripts/../.." && pwd)
[[ "$project" =~ ^is3-restore-[a-z0-9][a-z0-9-]+$ ]] || { echo '恢复需要独立的 is3-restore-* 项目' >&2; exit 2; }
[[ "${backup##*/}" =~ ^[0-9]{8}T[0-9]{6}Z$ ]]
[[ -z "$(docker ps -aq --filter "label=com.docker.compose.project=$project")" ]]
[[ -z "$(docker volume ls -q --filter "label=com.docker.compose.project=$project")" ]]
export IS3_BACKUP_DIR="$(dirname -- "$backup")"

(
  cd "$backup"
  sha256sum -c SHA256SUMS
)
python3 "$scripts/verify-upload-archive.py" "$backup/database-inventory.json" "$backup/legacy-uploads.tar"
compose=(docker compose --project-directory "$repo" --env-file "$environment" -p "$project" -f "$repo/docker-compose.prod.yml")
"${compose[@]}" up -d --no-build --wait --wait-timeout 120 postgres assets

sql() {
  "${compose[@]}" exec -T postgres sh -c 'exec psql -X -Atq -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"'
}
printf '%s\n' 'CREATE EXTENSION IF NOT EXISTS timescaledb;' 'SELECT timescaledb_pre_restore();' | sql
"${compose[@]}" exec -T postgres sh -c \
  'exec pg_restore -Fc --exit-on-error --no-owner --no-acl -U "$POSTGRES_USER" -d "$POSTGRES_DB"' < "$backup/database.dump"
printf '%s\n' 'SELECT timescaledb_post_restore();' 'ANALYZE;' | sql
inventory_sql=backup-inventory.sql
if ! grep -q '"inventoryVersion"' "$backup/database-inventory.json"; then
  inventory_sql=backup-inventory-v1.sql
  echo '历史快照，另行复核包内文件'
fi
cmp "$backup/database-inventory.json" <(sql < "$scripts/$inventory_sql")
python3 "$scripts/verify-backup-files.py" "$backup" <(sql < "$scripts/backup-inventory.sql")

"${compose[@]}" --profile maintenance run --rm -T --no-deps s3-archive restore "/backups/${backup##*/}" </dev/null
"${compose[@]}" run --rm -T --no-deps --entrypoint tar api -xf - -C /tmp/is3-uploaded-assets < "$backup/legacy-uploads.tar"
printf '隔离恢复核验完成 %s\n' "$project"
