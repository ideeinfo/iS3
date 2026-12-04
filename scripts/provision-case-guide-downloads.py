#!/usr/bin/env python3
"""将已发行的教学 ZIP 登记到一个环境的独立样本目录与数据库。"""
import argparse
from hashlib import sha256
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile


def install_file(source, destination, item):
    payload = source.read_bytes()
    digest = sha256(payload).hexdigest()
    if digest != item["sha256"] or len(payload) != item["byteSize"]:
        raise ValueError(f"{source.name} 文件与发行清单不符")
    if destination.exists():
        if sha256(destination.read_bytes()).hexdigest() != digest:
            raise ValueError(f"已有文件与发行清单不符 {destination}")
        return
    with tempfile.NamedTemporaryFile(dir=destination.parent) as candidate:
        candidate.write(payload)
        candidate.flush()
        os.fchmod(candidate.fileno(), 0o644)
        os.fsync(candidate.fileno())
        try:
            os.link(candidate.name, destination)
        except FileExistsError:
            if sha256(destination.read_bytes()).hexdigest() != digest:
                raise ValueError(f"并发登记内容不同 {destination}")


def provision(packages, samples, database):
    inventory = json.loads((packages / "downloads.json").read_text())
    if not inventory:
        raise ValueError("发行清单为空")
    folder = samples / "files" / "case-guides"
    folder.mkdir(parents=True, exist_ok=True)
    rows = []
    for key, item in inventory.items():
        digest = item["sha256"]
        if (not re.fullmatch(r"[a-z0-9-]+", key) or not re.fullmatch(r"[a-f0-9]{64}", digest)
                or item["assetId"] != "CASE-GUIDE-" + key.upper() or item["mediaType"] != "application/zip"
                or not re.fullmatch(r"[\w.~\-]+", item["projectId"]) or not re.fullmatch(r"[\w.~\-]+", item["version"])
                or item["filename"] != f"is3-{key}-configuration.zip" or item["file"] != f"case-guides/is3-{key}-{digest[:12]}.zip"):
            raise ValueError(f"无效的教学包登记项 {key}")
        install_file(packages / item["filename"], folder / Path(item["file"]).name, item)
        rows.append(dict(project_id=item["projectId"], asset_id=item["assetId"], version=item["version"],
                         media_type=item["mediaType"], byte_size=item["byteSize"], sha256=digest,
                         storage_key="sample:" + item["file"], scope="sandbox"))

    # 与 RegistryDemoBootstrap.seedAsset 使用相同的作用域和存储键，只登记清单内的不可变版本。
    sql = """
BEGIN;
SET LOCAL lock_timeout = '5s';
CREATE TEMP TABLE guide_release ON COMMIT DROP AS
 SELECT * FROM jsonb_to_recordset(:'guides'::jsonb) AS
 g(project_id text, asset_id text, version text, media_type text, byte_size bigint, sha256 text, storage_key text, scope text);
INSERT INTO asset_version (project_id,asset_id,version,media_type,byte_size,sha256,storage_key,scope)
 SELECT * FROM guide_release ON CONFLICT (project_id,asset_id,version) DO NOTHING;
DO $$ BEGIN
 IF EXISTS (SELECT * FROM guide_release EXCEPT SELECT project_id,asset_id,version,media_type,byte_size,sha256,storage_key,scope FROM asset_version)
 THEN RAISE EXCEPTION 'Existing teaching asset has different metadata'; END IF;
END $$;
COMMIT;
"""
    subprocess.run(["docker", "exec", "-i", database, "sh", "-c",
                    'exec psql -X -q -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" -v "guides=$1"',
                    "psql", json.dumps(rows)], input=sql, text=True, check=True)
    for row in rows:
        print(row["project_id"], row["asset_id"], row["version"], row["sha256"])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--packages", type=Path, required=True, help="含 downloads.json 的教学包发行目录")
    parser.add_argument("--samples", type=Path, required=True, help="目标环境挂载为 /samples 的主机目录")
    parser.add_argument("--pg-container", required=True, help="同一环境的 PostgreSQL 容器")
    args = parser.parse_args()
    provision(args.packages, args.samples, args.pg_container)
