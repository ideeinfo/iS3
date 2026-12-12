#!/usr/bin/env bash
# 仅使用独立的 CI 编排，测试卷不复用于后续空库启动。
set -Eeuo pipefail
target=${1:?缺少验收目录}
project=${2:?缺少验收项目}
[[ "$project" == is3-production-ci-* ]]
python3 -m unittest discover -s scripts/tests -p 'test_render_staging_ingress.py'
python3 -m unittest discover -s scripts/tests -p 'test_release*.py'
python3 scripts/check-deploy-guardrails.py --render-public | diff -u deploy/nginx/is3.ontobase.ai.13b-public.conf -
python3 -m pip install openpyxl==3.1.5
source "$target/runtime.env"
export IS3_IOT_PORT=29382
cat > "$target/test-ports.yml" <<'YML'
services:
  postgres:
    ports: ["127.0.0.1::5432"]
  assets:
    ports: ["127.0.0.1::8333"]
YML
compose=(docker compose --project-directory "$PWD" --env-file "$target/runtime.env" -p "$project-junit" -f docker-compose.prod.yml -f "$target/test-ports.yml")
trap '"${compose[@]}" down -v' EXIT
"${compose[@]}" up -d --wait --wait-timeout 180 --no-build postgres assets iot-flow
# 端口可访问时首个对象仍可能无法落盘。仅对独立测试卷做有界检查，不重跑失败用例。
timeout 120s "${compose[@]}" --profile maintenance run --rm -T --no-deps \
  --entrypoint python s3-archive - < deploy/production/ci-s3-ready.py
"${compose[@]}" exec -T postgres sh -ec 'psql -X -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"' <<'SQL'
CREATE EXTENSION IF NOT EXISTS timescaledb;
CREATE EXTENSION IF NOT EXISTS postgis;
CREATE EXTENSION IF NOT EXISTS age;
CREATE EXTENSION IF NOT EXISTS pg_trgm;
SQL
export IS3_TEST_JDBC_URL="jdbc:postgresql://$("${compose[@]}" port postgres 5432)/is3"
export IS3_TEST_DB_USER=is3 IS3_TEST_DB_PASSWORD="$POSTGRES_PASSWORD"
export IS3_TEST_IOT_PY_URL="http://$("${compose[@]}" port iot-flow 8082)"
export IS3_TEST_S3_ENDPOINT="http://$("${compose[@]}" port assets 8333)"
export AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_EC2_METADATA_DISABLED=true
export IS3_TEST_OFFICIAL_ROOT="$target/registry-fixture"
python3 scripts/prepare-ci-registry-fixture.py "$IS3_TEST_OFFICIAL_ROOT"
mvn -B -f services/is3-base-java/pom.xml clean test
python3 scripts/check-junit-reports.py
node scripts/check-engineering-values.cjs
# 仅归档用例名和结果，避免收集测试进程环境及输出。
python3 - <<'PY'
import json
from pathlib import Path
import xml.etree.ElementTree as ET

cases = []
for report in sorted(Path("services/is3-base-java/target/surefire-reports").glob("TEST-*.xml")):
    cases.extend({"class": case.attrib["classname"], "name": case.attrib["name"], "result": "passed"}
                 for case in ET.parse(report).getroot().findall("testcase"))
print(json.dumps(cases, ensure_ascii=False))
PY
