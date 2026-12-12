#!/usr/bin/env python3
"""只读根盘空间，按北京时间等时刻和每日峰值核查扩容条件。"""
import argparse
import json
import math
import os
from datetime import datetime, timedelta, timezone
from pathlib import Path
from statistics import median

ZONE = timezone(timedelta(hours=8))
GIB = 1024 ** 3
SLOTS = 24 * 12


def read_disk():
    info = os.statvfs("/")
    return {
        "time": datetime.now(ZONE).isoformat(timespec="seconds"),
        "total": info.f_blocks * info.f_frsize,
        "used": (info.f_blocks - info.f_bfree) * info.f_frsize,
        "available": info.f_bavail * info.f_frsize,
    }


def percentage(row):
    return 100 * row["used"] / (row["used"] + row["available"])


def summarize(rows):
    slots, days = {}, {}
    max_slot = None
    for row in rows:
        stamp = datetime.fromisoformat(row["time"])
        if stamp.tzinfo is None or min(row["used"], row["available"]) < 0 or not 0 < row["used"] + row["available"] <= row["total"]:
            raise ValueError("根盘样本缺少时区或容量无效")
        slot = int(stamp.timestamp()) // 300
        if max_slot is not None and slot < max_slot:
            raise ValueError("采样时间倒退")
        max_slot = slot
        slots.setdefault(slot, row)
        day = stamp.astimezone(ZONE).date().isoformat()
        group = days.setdefault(day, {"slots": set(), "peak": row, "minAvailable": row["available"]})
        group["slots"].add(slot)
        if percentage(row) > percentage(group["peak"]):
            group["peak"] = row
        group["minAvailable"] = min(group["minAvailable"], row["available"])
    if not slots:
        raise ValueError("没有根盘实测记录")
    history = [{"date": key, "samples": len(val["slots"]), "peakUsed": val["peak"]["used"],
                "peakAt": val["peak"]["time"], "peakPercent": round(percentage(val["peak"]), 3),
                "minAvailable": val["minAvailable"]} for key, val in days.items()]
    latest = rows[-1]
    available = latest["available"]
    used = latest["used"]
    # 以最新五分钟区间为固定时点，缺测不插值，不以同一天内的多次记录代替多天。
    result = {"latest": latest, "first": rows[0]["time"], "daily": history, "samples": len(slots),
              "alert": math.ceil(percentage(latest)) >= 85 or available < 20 * GIB,
              "review": False, "windows": {}}
    for length in (7, 14):
        start = max_slot - length * SLOTS
        points = [slots.get(i) for i in range(start, max_slot + 1, SLOTS)]
        entry = {"sameTime": [p for p in points if p], "intervals": [], "ready": False}
        result["windows"][str(length)] = entry
        if not all(points) or len({p["total"] for p in points}) != 1:
            continue
        if (datetime.fromisoformat(points[-1]["time"]) - datetime.fromisoformat(points[0]["time"])).total_seconds() < 86400 * length - 60:
            continue
        for i in range(length):
            hour = start + i * SLOTS
            chunk = [slots[t] for t in range(hour + 1, hour + SLOTS + 1) if t in slots]
            peak = max(chunk, key=percentage)
            entry["intervals"].append({"end": points[i + 1]["time"], "samples": len(chunk),
                                       "growth": points[i+1]["used"] - points[i]["used"],
                                       "peakAt": peak["time"], "peakUsed": peak["used"]})
        # 逐日给出覆盖率。缺一天的峰值观察就不判成十四天完成。
        if any(item["samples"] < SLOTS * .95 for item in entry["intervals"]):
            continue
        daily = median(r["growth"] for r in entry["intervals"])
        limit = min(.85 * (used + available) - used, available - 20 * GIB)
        days_left = max(0, limit / daily) if daily > 0 else None
        entry.update(ready=True, medianGrowthBytes=daily, daysToLimit=days_left,
                     plannedGiB=math.ceil(((used + 365 * max(0, daily)) / GIB + 50) / .7))
        if days_left is not None and days_left <= 30:
            result["review"] = True
    recent = [slots.get(max_slot - k * SLOTS) for k in (2, 1, 0)]
    if result["alert"] or all(p is not None and percentage(p) > 80 for p in recent):
        result["review"] = True
    return result


def write_report(directory, sample):
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    path = directory / "capacity.jsonl"
    if sample:
        with path.open("a", encoding="utf-8") as out:
            out.write(json.dumps(read_disk()) + "\n")
    report = summarize([json.loads(line) for line in path.read_text(encoding="utf-8").splitlines()])
    tmp = directory / "trend.tmp"
    tmp.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    tmp.replace(directory / "trend.json")
    if sample and report["windows"]["14"]["ready"]:
        elapsed = datetime.fromisoformat(report["latest"]["time"]) - datetime.fromisoformat(report["first"])
        if elapsed >= timedelta(days=14):
            (directory / "complete").write_text(report["latest"]["time"] + "\n", encoding="utf-8")
    print(json.dumps({"time": report["latest"]["time"], "samples": report["samples"],
                      "alert": report["alert"], "review": report["review"],
                      "days": [k for k,v in report["windows"].items() if v["ready"]]}))


if __name__ == "__main__":
    os.umask(0o077)
    parser = argparse.ArgumentParser()
    parser.add_argument("directory", type=Path)
    parser.add_argument("--sample", action="store_true")
    args = parser.parse_args()
    write_report(args.directory, args.sample)
