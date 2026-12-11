#!/usr/bin/env bash
set -Eeuo pipefail
umask 077

environment=${1:?缺少生产环境文件}
backup_root=${2:?缺少专用备份目录}
project=${3:-is3-production}
override=${4:-}
scripts=$(cd -- "$(dirname -- "$0")" && pwd)
repo=$(cd -- "$scripts/../.." && pwd)

install -d -m 0700 "$backup_root"
export IS3_BACKUP_DIR="$(cd -- "$backup_root" && pwd -P)"
exec 9>"$IS3_BACKUP_DIR/.backup.lock"
flock -n 9
compose=(docker compose --project-directory "$repo" --env-file "$environment" -p "$project"
  -f "$repo/docker-compose.prod.yml")
if [[ -n "$override" ]]; then compose+=(-f "$override"); fi

stamp=$(date -u +%Y%m%dT%H%M%SZ)
test ! -e "$IS3_BACKUP_DIR/$stamp"
staging=$(mktemp -d "$IS3_BACKUP_DIR/.stage.XXXXXX")
cleanup() {
  local status=$?
  if [[ -n "${snapshot_pid:-}" ]]; then kill "$snapshot_pid" 2>/dev/null || true; fi
  if [[ "$status" -ne 0 ]]; then rm -rf -- "$staging"; fi
}
trap cleanup EXIT

# 导出同一个只读快照，数据库归档和文件引用清单采用同一时点。
coproc DB_SNAPSHOT {
  "${compose[@]}" exec -T postgres sh -c 'exec psql -X -Atq -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"'
}
snapshot_pid=$DB_SNAPSHOT_PID
exec {to_db}>&"${DB_SNAPSHOT[1]}"
exec {from_db}<&"${DB_SNAPSHOT[0]}"
printf 'BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;\nSELECT pg_export_snapshot();\n' >&"$to_db"
IFS= read -r -t 30 snapshot <&"$from_db"
[[ "$snapshot" =~ ^[[:xdigit:]]+-[[:xdigit:]]+-[[:digit:]]+$ ]]
"${compose[@]}" exec -T postgres sh -c \
  'exec pg_dump -U "$POSTGRES_USER" -d "$POSTGRES_DB" -Fc --snapshot="$1"' _ "$snapshot" > "$staging/database.dump"
cat "$scripts/backup-inventory.sql" >&"$to_db"
IFS= read -r -t 60 inventory <&"$from_db"
printf '%s\n' "$inventory" > "$staging/database-inventory.json"
printf 'COMMIT;\n\\q\n' >&"$to_db"
exec {to_db}>&- {from_db}<&-
wait "$snapshot_pid"
snapshot_pid=
"${compose[@]}" exec -T postgres pg_restore --list < "$staging/database.dump" > /dev/null

"${compose[@]}" exec -T api tar -cf - -C /tmp/is3-uploaded-assets . > "$staging/legacy-uploads.tar"
python3 "$scripts/verify-upload-archive.py" "$staging/database-inventory.json" "$staging/legacy-uploads.tar"
"${compose[@]}" --profile maintenance run --rm -T --no-deps s3-archive backup "/backups/${staging##*/}" </dev/null
(
  cd "$staging"
  sha256sum database.dump database-inventory.json legacy-uploads.tar s3/manifest.json > SHA256SUMS
  sha256sum -c SHA256SUMS
)
mv -T "$staging" "$IS3_BACKUP_DIR/$stamp"
printf '备份已完成 %s/%s\n' "$IS3_BACKUP_DIR" "$stamp"
