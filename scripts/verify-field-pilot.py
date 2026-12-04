#!/usr/bin/env python3
"""Cross-check a field team's recorded device, solver, scene and terminal exports."""
import argparse
import hashlib
import json
from collections import Counter
from datetime import datetime
from decimal import Decimal
from pathlib import Path


def require(condition, message):
    if not condition:
        raise ValueError(message)


def timestamp(value):
    t = datetime.fromisoformat(value.replace("Z", "+00:00"))
    require(t.utcoffset() is not None, "时间必须带时区")
    return t


def decimal(value):
    number = Decimal(str(value))
    require(number.is_finite(), "测值或容差不是有限数")
    return number


def check(manifest):
    root = manifest.parent.resolve()
    spec = json.loads(manifest.read_bytes())
    digests = {}

    def evidence(key, parse=True):
        ref = spec["files"][key]
        f = (root / ref["path"]).resolve()
        require(f.is_relative_to(root) and f.is_file(), f"缺少证据 {key}")
        raw = f.read_bytes()
        digest = hashlib.sha256(raw).hexdigest()
        require(raw and digest == ref["sha256"], f"证据摘要不符 {key}")
        digests[key] = digest
        return json.loads(raw) if parse else raw

    project, point = spec["projectId"], spec["pointId"]
    require(all(isinstance(spec.get(k), str) and spec[k].strip() for k in
                ("projectId", "pointId", "deviceId", "channel", "rawField", "rawUnit", "unit")), "设备、工程或测点标识缺失")
    start, end = map(timestamp, (spec["disconnectedAt"], spec["reconnectedAt"]))
    require(start < end, "断连时间区间无效")
    frames = {}
    for line in evidence("deviceFrames", False).splitlines():
        r = json.loads(line)
        if (r["deviceId"], r["channel"]) != (spec["deviceId"], spec["channel"]):
            continue
        key = (timestamp(r["sampledAt"]), r["seq"])
        value = decimal(r["payload"][spec["rawField"]])
        require(frames.setdefault(key, value) == value, "设备同一序号和时间的帧内容冲突")
    require(any(k[0] < start for k in frames) and any(k[0] >= end for k in frames), "需提供断连前和恢复后的设备帧")
    offline = [k for k in frames if start <= k[0] < end]
    require(offline, "缺少断连期间的原始设备帧")
    observations = evidence("observations")
    require((observations["projectId"],observations["pointId"]) == (project,point), "观测导出工程或测点不符")
    seen = Counter()
    for row in observations["items"]:
        require(row["pointId"] == point and row["rawUnit"] == spec["rawUnit"] and row["unit"] == spec["unit"], "观测点或单位不符")
        sampled, received = map(timestamp, (row["sampledAt"],row["receivedAt"]))
        if start <= sampled < end:
            require(received >= end, "断连期间观测没有在恢复后补传")
        raw = decimal(row["rawValue"])
        expected = raw * decimal(spec["factor"]) + decimal(spec.get("offset",0))
        tolerance = decimal(spec["measurementTolerance"])
        require(tolerance >= 0 and abs(decimal(row["value"]) - expected) <= tolerance, "平台观测换算不符")
        seen[(sampled,raw)] += 1
    require(seen == Counter((when,raw) for (when,_),raw in frames.items()), "平台观测与现场帧的时间、数量或值不符")

    reference, solved = evidence("reference"), evidence("solver")
    require(digests["reference"] != digests["solver"], "专业计算结果与独立基准必须各有来源")
    for field in ("caseId","inputSha256","unit"):
        require(reference[field] and reference[field] == solved[field], f"专业算例的 {field} 不符")
    evidence("solverInput",False)
    require(solved["inputSha256"] == digests["solverInput"] and solved["projectId"] == project
            and solved["observationSha256"] == digests["observations"], "求解输入、观测来源或工程不符")
    require(isinstance(solved.get("solverVersion"), str) and solved["solverVersion"].strip(), "缺少求解器版本")
    require(reference["values"].keys() == solved["values"].keys() and reference["values"], "独立基准比较项不一致")
    tol = decimal(reference["absoluteTolerance"])
    require(tol >= 0, "数值容差无效")
    max_error = max(abs(decimal(solved["values"][k])-decimal(v)) for k,v in reference["values"].items())
    require(max_error <= tol, "独立计算与专业基准不符")
    scene = evidence("scene")
    require(scene["projectId"] == project and scene["pointId"] == point and scene["resultId"] == solved["resultId"]
            and scene["unit"] == solved["unit"] and scene["objectId"] in solved["values"], "场景选点与专业结果不对应")
    require(abs(decimal(scene["displayValue"])-decimal(solved["values"][scene["objectId"]])) <= tol
            and all(solved.get(key) and solved[key] == scene.get(key) for key in ("modelVersion", "crs")),
            "定位结果值、模型版本或坐标系不符")
    evidence("sceneCapture",False)
    platform, terminal = evidence("publication"), evidence("terminal")
    require(platform["projectId"] == project and platform["resultId"] == solved["resultId"], "回执工程或专业结果不符")
    pub = platform["publication"]
    require(all(terminal[k] == pub[k] for k in ("publicationId","version","target")) and pub["objectId"] == scene["objectId"],
            "平台版本、终端或发布对象不符")
    ack = terminal["receipt"]
    proof_ref = ack.get("evidenceRef")
    require(ack["stage"] in ("displayed", "broadcast") and isinstance(proof_ref, dict)
            and all(proof_ref.get(field) for field in ("assetId", "version")), "终端尚无带版本证据的展示或播报回执")
    require(any(r["receiptId"] == ack["receiptId"] and r["stage"] == ack["stage"] and r.get("evidenceRef") == ack["evidenceRef"]
                and timestamp(r["occurredAt"]) == timestamp(ack["occurredAt"]) for r in platform["receipts"]), "终端回执未在平台对应版本中找到")
    evidence("terminalProof",False)
    require(terminal["proofSha256"] == digests["terminalProof"], "终端回执证据摘要不符")
    return {"projectId":project,"pointId":point,"deviceId":spec["deviceId"],"frames":len(frames),"replayed":len(offline),
            "caseId":solved["caseId"],"resultId":solved["resultId"],"maxError":str(max_error),"unit":solved["unit"],
            "receiptId":ack["receiptId"],"fileSha256":digests}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest",type=Path)
    args = parser.parse_args()
    try:
        print(json.dumps(check(args.manifest),ensure_ascii=False,indent=2))
    except (KeyError, TypeError, ArithmeticError, OSError, ValueError) as error:
        parser.exit(1, f"现场证据校验失败 · {error}\n")
