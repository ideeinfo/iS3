#!/usr/bin/env python3
"""将三个案例的原件和业务列组成可重复生成的操作练习包。"""
import argparse
import base64
import csv
import hashlib
import io
import json
from datetime import datetime, timedelta
from pathlib import Path
import struct
from zipfile import ZipFile, ZipInfo, ZIP_DEFLATED

FILES = Path(__file__).resolve().parents[1] / "samples/files"
SOURCE = {"water": "is3-water-full-b6dee0c7b0ca.zip", "bridge": "is3-bridge-5110da483e24.zip",
          "energy": "is3-energy-7843d676e89c.zip"}


def table(header, rows):
    stream = io.StringIO()
    writer = csv.writer(stream)
    writer.writerow(header.split(","))
    writer.writerows(rows)
    return stream.getvalue().encode("utf-8-sig")


def binary_model(data):
    model = json.loads(data)
    buffer, = model["buffers"]
    binary = base64.b64decode(buffer.pop("uri").split(";base64,", 1)[1], validate=True)
    assert len(binary) == buffer["byteLength"]
    binary += bytes(-len(binary) % 4)
    header = json.dumps(model, ensure_ascii=False, separators=(",", ":")).encode()
    header += b" " * (-len(header) % 4)
    return (struct.pack("<4sII", b"glTF", 2, 28 + len(header) + len(binary))
            + struct.pack("<I4s", len(header), b"JSON") + header
            + struct.pack("<I4s", len(binary), b"BIN\0") + binary)


def history(files, point, device, channel, field, frames):
    files[point + "-试采.csv"] = table("deviceId,channel,sampledAt,seq,field,value",
        [(device, channel, time, i, field, value) for i, (time, value) in enumerate(frames[:2], 1)])
    files[point + "-历史.csv"] = table("sampledAt,deviceId,channel,seq," + field,
        [(time, device, channel, i, value) for i, (time, value) in enumerate(frames, 1)])


def water(source):
    files = {name: source.read(name) for name in source.namelist() if not name.endswith("/")}
    for point, trial in [("PT-01", "北入口水尺报文.csv"), ("PT-02", "备用水尺报文.csv")]:
        data = csv.DictReader(io.StringIO(files[trial].decode("utf-8-sig")))
        files[point+"历史补录.csv"] = table("sampledAt,deviceId,channel,seq,depth_mm",
            [[r[k] for k in ("sampledAt", "deviceId", "channel", "seq", "value")] for r in data])
    return files


def bridge(source):
    files = {"桥梁台账.csv": source.read("05-registry.csv"), "桥梁结构.fbx": source.read("models/bridge-structure.fbx"),
             "裂缝测点.fbx": source.read("models/bridge-crack-gauges.fbx"),
             "桥梁装配.glb": binary_model(source.read("models/display-bridge.gltf"))}
    data = json.loads((FILES / "bridge-crack-metrics.json").read_bytes())
    results = []
    for row in data["items"]:
        point = row["objectId"]
        device = "GAUGE-" + point
        results.append((point, device, "crack", data["sampledAt"], row["crackWidth"]))
        start = datetime.fromisoformat(data["sampledAt"]) - timedelta(minutes=35)
        # 08:30 与原成果对齐，其余取值仅用于等间距频谱验收。
        frames = [((start + timedelta(minutes=i*5)).isoformat(), round(row["crackWidth"] + delta, 4))
                  for i, delta in enumerate([.01, 0, -.01, 0] * 2)]
        history(files, point, device, "crack", "crack_mm", frames)
    files["裂缝读数.csv"] = table("pointId,deviceId,channel,sampledAt,crack_mm", results)
    node = json.loads((FILES / "mesh-bridge.json").read_bytes())["nodes"][0]
    values = json.loads((FILES / "bridge-values.json").read_bytes())
    files["节点映射.csv"] = table("objectId,node,displayNode,east_m,north_m,up_m,positive",
        [(node["objectId"], node["id"], node["displayNode"], *node["enu"], values["positive"])])
    files["两期位移.csv"] = table("phase,node,sampledAt,displacement_mm",
        [(phase, node["id"], time, value) for phase, pair in (("base", [r[1]*1000 for r in values["frames"]]),
         ("recompute", [1.8, 2.8])) for (time, _), value in zip(values["frames"], pair)])
    files["说明.txt"] = ("台账中 AREA-NEW-PROJECT 换成新工程根区域编号。08:30 的裂缝读数和两期节点位移来自原案例。"
                       "各点前七个时次为频谱验收合成序列，非现场实测。试采仅用于验证绑定，历史表用于补录。").encode()
    return files


def energy(source):
    files = {"建筑原件.fbx": source.read("models/siping-buildings.fbx"),
             "建筑装配.glb": binary_model(source.read("models/campus-buildings.gltf"))}
    data = json.loads((FILES / "case-spatial/siping/building-electricity-history.json").read_bytes())
    files["建筑年电量.csv"] = table("buildingId,year,area_m2,electricity_kwh",
        [(r["objectId"], r["year"], r["buildingArea"], r["yearElectricity"]) for r in data["items"]])
    buildings = json.loads((FILES / "building-energy-metrics.json").read_bytes())["items"]
    registry = [("AREA-SPL", "AREA-NEW-PROJECT", "area", "四平路建筑能耗计算区")]
    meters, rows = [], []
    for i, (r, value) in enumerate(zip(buildings, [423390, 220250, 276750, 224730])):
        code, name = r["objectId"], r["buildingName"]
        floor, point, device = "L1-" + code, "METER-" + code, "POWER-" + code
        registry += [(code, "AREA-SPL", "facility", name), (floor, code, "zone", name + "一层（练习）"),
                     (point, floor, "point", name + "分表")]
        meters.append((code, floor, point, device, "electricity"))
        start = datetime.fromisoformat("2026-11-15T23:45:00+08:00")
        frames = [((start + timedelta(minutes=15*n)).isoformat(), wh) for n, wh in
                  enumerate([value, value+1000, None if i == 0 else value+2000, 0 if i == 1 else value+3000])]
        history(files, point, device, "electricity", "electricity_wh", frames)
        rows.extend((point, time, wh) for time, wh in frames)
    files["建筑台账.csv"] = table("rowNo,objectId,parentId,kind,name", [(n, *r) for n, r in enumerate(registry, 2)])
    files["楼层分表.csv"] = table("buildingId,floorId,pointId,deviceId,channel", meters)
    files["分表区间电量.csv"] = table("pointId,sampledAt,electricity_wh", rows)
    files["说明.txt"] = ("台账中 AREA-NEW-PROJECT 换成新工程根区域编号。年电量和面积用于核对原工程的能耗强度。"
                       "一层和分表为练习映射。区间用电量为跨日验收样本，单位 Wh，空白表示缺测，零值有效。"
                       "首条按原案例试采值换算，后续为合成数据。不得将区间样本与年度电量合并使用。").encode()
    return files


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    for key, prepare in (("water", water), ("bridge", bridge), ("energy", energy)):
        with ZipFile(FILES/"case-guides"/SOURCE[key]) as z:
            data = prepare(z)
            data["资料来源及许可.md"] = z.read("资料来源及许可.md")
        target = args.output / f"is3-{key}-inputs-configuration.zip"
        with ZipFile(target, "w") as dest:
            for name, payload in sorted(data.items()):
                if Path(name).suffix.lower() not in {".asc",".tif",".webp",".csv",".glb",".fbx",".md",".txt"}:
                    raise ValueError(name)
                info = ZipInfo(name, date_time=(2026, 12, 12, 0, 0, 0))
                info.compress_type = ZIP_DEFLATED
                dest.writestr(info, payload)
        print(key, len(data), target.stat().st_size, hashlib.sha256(target.read_bytes()).hexdigest())


if __name__ == "__main__":
    main()
