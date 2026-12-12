#!/usr/bin/env python3
"""对账完整桶清单和数据库快照，仅生成本机受限报告，不提供删除操作。"""
import argparse
import hashlib
import json
import os
import re
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import quote

HOLD_DAYS = 30
STAMP = "%Y%m%dT%H%M%SZ"


def digest(text):
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def moment(stamp):
    return datetime.strptime(stamp, STAMP).replace(tzinfo=timezone.utc)


def upload_prefix(parts):
    # 对齐 DataServiceAdapter.keySegment 的 Java URLEncoder 规则。
    project, asset, version = (quote(s, safe="*-._").replace("~", "%7E") for s in parts)
    return f"projects/{project}/assets/{asset}/{version}/"


def read_history(root, current):
    retained, unavailable = {}, []
    for folder in sorted(root.iterdir()):
        if not re.fullmatch(r"\d{8}T\d{6}Z", folder.name) or folder.name >= current:
            continue
        try:
            raw = (folder / "database-inventory.json").read_bytes()
            expected = hashlib.sha256(raw).hexdigest() + "  database-inventory.json"
            if folder.is_symlink() or expected not in (folder / "SHA256SUMS").read_text().splitlines():
                raise ValueError("缺少历史清单摘要")
            for key, sha in json.loads(raw)["s3"].items():
                retained.setdefault(key, set()).add(sha.lower())
        except (ValueError, OSError, AttributeError, KeyError, TypeError):
            unavailable.append(folder.name)
    return retained, unavailable


def reconcile(stamp, ledger, inventory, objects, history, previous=None):
    now = moment(stamp)
    if ledger["unknown"] or ledger["references"] != inventory["references"]:
        raise ValueError("引用总数或存储类型无法核对")
    required, sizes, sources = {}, {}, Counter()
    for key, sha, size, kind in ledger["s3"]:
        if not key or not re.fullmatch("[0-9a-f]{64}", sha) or size < 0:
            raise ValueError("S3 引用格式错误")
        if required.setdefault(key, sha) != sha or sizes.setdefault(key, size) != size:
            raise ValueError("同一键关联不同摘要或长度")
        sources[kind] += 1
    if required != inventory["s3"]:
        raise ValueError("引用明细和备份清单不一致")
    pending = {upload_prefix(parts) for parts in ledger["pending"]}
    sessions = set(ledger["sessionObjects"])
    offline = {"offline/" + digest(project) + "/" + sha for project, sha in ledger["offlinePending"]}
    retained, unavailable = history
    seen, extra, counts = set(), [], Counter()
    prior = {(item["keyHash"], item["sha256"]): item["firstSeen"] for item in (previous or {}).get("extra", [])
             if item["state"] in ("held", "review")}
    for index, item in enumerate(objects):
        key, sha = item["key"], item["sha256"]
        if key in seen or not key or not re.fullmatch("[0-9a-f]{64}", sha) or item["size"] < 0:
            raise ValueError("对象标识重复或无效")
        seen.add(key)
        if key in required:
            if required[key] != sha or sizes[key] != item["size"]:
                raise ValueError("对象长度或摘要不符")
            continue
        prefix = key.rpartition("/")[0] + "/"
        identity = digest(key)
        first = stamp
        if key in sessions or prefix in pending:
            state = "upload"
        elif key in offline:
            state = "offlinePending"
        elif key in retained:
            state = "retained" if sha in retained[key] else "historyMismatch"
        elif unavailable:
            state = "unknownHistory"
        else:
            first = prior.get((identity, sha), stamp)
            if moment(first) > now:
                raise ValueError("对象观察日期倒置")
            state = "review" if (now - moment(first)).days >= HOLD_DAYS else "held"
        counts[state] += 1
        extra.append(dict(index=index, keyHash=identity, sha256=sha, size=item["size"], firstSeen=first, state=state))
    if required.keys() - seen:
        raise ValueError("清单缺少登记的 S3 对象")
    return dict(snapshot=stamp, holdDays=HOLD_DAYS, objects=len(seen), referencedKeys=len(required),
                references=ledger["references"], allSources=ledger["byKind"] or {}, s3Sources=dict(sources),
                uploadSessions=len(ledger["pending"]), pendingOffline=len(ledger["offlinePending"]),
                historicalKeys=len(retained), unavailableHistory=unavailable, extraCounts=dict(counts), extra=extra)


def audit(snapshot, ledger):
    root = snapshot.parent
    folder = root / ".storage-audit"
    folder.mkdir(mode=0o700, exist_ok=True)
    if folder.is_symlink():
        raise ValueError("报告目录不允许使用符号链接")
    past = sorted(p for p in folder.glob("*.json") if re.fullmatch(r"\d{8}T\d{6}Z", p.stem) and p.stem < snapshot.name)
    previous = json.loads(past[-1].read_text()) if past else None
    inventory = json.loads((snapshot / "database-inventory.json").read_text())
    objects = json.loads((snapshot / "s3" / "manifest.json").read_text())
    result = reconcile(snapshot.name, json.loads(ledger.read_text()), inventory, objects,
                       read_history(root, snapshot.name), previous)
    tmp = folder / (snapshot.name + ".tmp")
    tmp.write_text(json.dumps(result, ensure_ascii=False, indent=2, sort_keys=True) + "\n")
    tmp.replace(folder / (snapshot.name + ".json"))
    print("S3 对账完成", result["snapshot"], "对象", result["objects"], "登记键", result["referencedKeys"],
          "其他分类", result["extraCounts"], "不可核验历史", len(result["unavailableHistory"]))


if __name__ == "__main__":
    os.umask(0o077)
    parser = argparse.ArgumentParser()
    parser.add_argument("snapshot", type=Path)
    parser.add_argument("ledger", type=Path)
    args = parser.parse_args()
    audit(args.snapshot, args.ledger)
