"""按 NS23 测绘边界和明确的情景参数计算三个相通分区的积水过程。"""
import argparse
import bisect
import hashlib
import json
import math
from datetime import datetime, timedelta
from pathlib import Path

from shapely.geometry import Polygon, box


ROOT = Path(__file__).resolve().parents[2]
SLOPE = 0.06
STEP = 5
IDS = ("NW", "MID", "SE")
LABELS = (("西北段", "Northwest"), ("中段", "Middle"), ("东南段", "Southeast"))


def sections(records, metadata):
    feature = records["structure"]
    assert feature["attributes"]["STR_NO"] == "NS23"
    east, north, _ = metadata["gridOrigin"]
    paths = [p for r in records["routes"] for line in r["geometry"]["paths"] for p in line]
    start, end = min(paths), max(paths)
    dx, dy = end[0] - start[0], end[1] - start[1]
    length = math.hypot(dx, dy)
    ux, uy = dx / length, dy / length
    # 路线中轴定横向零点，建模原点和场景 GLB 共用香港方格网坐标。
    offset = -(start[0] - east) * uy + (start[1] - north) * ux
    def uv(p):
        e, n = p[0] - east, p[1] - north
        return e * ux + n * uy, -e * uy + n * ux - offset
    def ring(poly):
        return [[round(u * ux - (v + offset) * uy, 5), round(u * uy + (v + offset) * ux, 5)]
                for u, v in list(poly.exterior.coords)[:-1]] if not poly.is_empty and poly.area > 1e-8 else []
    area = Polygon([uv(p) for p in feature["geometry"]["rings"][0]])
    lo, bot, hi, top = area.bounds
    bands = [lo + (hi - lo) * i / 3 for i in range(4)]
    zones = [area.intersection(box(a, bot - 1, b, top + 1)) for a, b in zip(bands, bands[1:])]
    assert abs(sum(poly.area for poly in zones) - feature["attributes"]["Shape_Area"]) < .01
    return zones, ring


class Storage:
    def __init__(self, polygon):
        self.polygon = polygon
        # 对横向线性坡面做面积积分，蓄水量等于水深在湿润区域上的积分。
        self.volumes = [self.at(i / 100)[0] for i in range(201)]

    def at(self, depth):
        if depth <= 0:
            return 0., Polygon()
        left, _, right, _ = self.polygon.bounds
        reach = depth / SLOPE
        halves = [self.polygon.intersection(box(left - 1, a, right + 1, b)) for a, b in [(-reach, 0), (0, reach)]]
        volume = sum(p.area * (depth - SLOPE * abs(p.centroid.y)) for p in halves if p.area > 0)
        return volume, self.polygon.intersection(box(left - 1, -reach, right + 1, reach))

    def depth(self, volume, exact=False):
        if volume <= 0:
            return 0.
        i = bisect.bisect_left(self.volumes, volume)
        if i >= len(self.volumes):
            raise ValueError("蓄水量超出情景计算范围")
        lo, hi = (i - 1) / 100, i / 100
        if not exact:
            return lo + .01 * (volume - self.volumes[i - 1]) / (self.volumes[i] - self.volumes[i - 1])
        for _ in range(28):
            mid = (lo + hi) / 2
            if self.at(mid)[0] < volume:
                lo = mid
            else:
                hi = mid
        return (lo + hi) / 2


def simulate(records, meta, rain, facility):
    zones, ring = sections(records, meta)
    stores = [Storage(p) for p in zones]
    start = datetime.fromisoformat(rain["rows"][1][0])
    assert start.strftime("%H:%M") == "08:15" and rain["rows"][2][0] == (start + timedelta(minutes=15)).isoformat()
    first, second = rain["rows"][1][1], rain["rows"][2][1]
    rainfall = [first, (2 * first + second) / 3, (first + 2 * second) / 3, second, 38, 62, 76, 32, 12, 4]
    # 汇水面积、径流系数、横坡、交换系数和排水能力均为场景假设。
    catchment, runoff = (2800, 950), (.65, .55)
    conductance = .10
    volume = [0., 0., 0.]
    entered = drained = 0.
    frames = []
    for sec in range(0, 2701, STEP):
        i = sec // 300
        if sec % 300 == 0:
            rows = []
            for zone, store, v in zip(IDS, stores, volume):
                h = store.depth(v, exact=True)
                check_volume, wet = store.at(h)
                assert abs(check_volume - v) < 1e-5
                rows.append({"zoneId": zone, "depthM": round(h, 4), "volumeM3": round(v, 4),
                             "wetAreaM2": round(wet.area, 4), "wetRing": ring(wet)})
            assert abs(sum(volume) - entered + drained) < 1e-7
            frames.append({"time": (start + timedelta(seconds=sec)).isoformat(), "zones": rows,
                           "inflowM3": round(entered, 4), "drainedM3": round(drained, 4)})
        if sec == 2700:
            break
        mix = (sec % 300 + STEP / 2) / 300
        rate = (rainfall[i] * (1 - mix) + rainfall[i + 1] * mix) / 3_600_000
        inputs = [rate * a * c * STEP for a, c in zip(catchment, runoff)]
        volume[0] += inputs[0]
        volume[2] += inputs[1]
        entered += sum(inputs)
        heights = [storage.depth(v) for storage, v in zip(stores, volume)]
        # 两段交换用同一时刻的水头，所有外排和交换均受可用水量约束。
        flows = [conductance * (a - b) * STEP for a, b in zip(heights, heights[1:])]
        for j, flow in enumerate(flows):
            amount = max(-volume[j + 1], min(volume[j], flow))
            volume[j] -= amount
            volume[j + 1] += amount
        pump = (.006 if sec < 1800 else .030) * STEP
        out = min(volume[1], pump)
        volume[1] -= out
        drained += out
    return {"schemaVersion": 1, "objectId": facility["id"], "kind": "scenario-simulation", "unit": "m",
            "modelRef": facility["model"], "coordinateSystem": "facility-local-ENU", "verticalDatum": facility["anchor"]["verticalDatum"],
            "referenceHeightM": facility["anchor"]["heightM"], "method": "three-zone-storage-balance",
            "assumptions": {"stepSeconds": STEP, "transverseSlope": SLOPE, "catchmentM2": catchment,
                            "runoffCoefficients": runoff, "conductanceM2s": conductance,
                            "centralDrainM3s": [.006, .030], "drainChangeTime": (start + timedelta(minutes=30)).isoformat(),
                            "rainMmPerHour": rainfall, "initialStorageM3": 0, "rainSource": "RAIN v1"},
            "zones": [{"id": k, "zh": zh, "en": en, "areaM2": round(p.area, 4), "ring": ring(p)}
                      for k, (zh, en), p in zip(IDS, LABELS, zones)], "frames": frames}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("records", type=Path, help="NS23-公开记录.json")
    parser.add_argument("output", type=Path)
    parser.add_argument("--setup", type=Path, required=True, help="声明测绘设施锚点的工程配置 JSON")
    args = parser.parse_args()
    facility = json.loads(args.setup.read_bytes())["profile"]["surveyedFacility"]
    if not isinstance(facility.get("anchor"), dict):
        parser.error("profile.surveyedFacility.anchor 缺失")
    files = ROOT / "samples/files"
    data = simulate(json.loads(args.records.read_bytes()), json.loads((files/"case-spatial/shatin/ns23/sources.json").read_bytes()),
                    json.loads((files/"rain.json").read_bytes()), facility)
    data["surveyRecordSha256"] = hashlib.sha256(args.records.read_bytes()).hexdigest()
    args.output.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
