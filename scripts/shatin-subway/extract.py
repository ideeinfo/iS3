"""按路政署 NS23 设施边界裁切地政总署设施原网格，输出米制、Z 向上的局部坐标。"""
import argparse
import hashlib
import json
from pathlib import Path

import numpy as np
from pyproj import Transformer
from shapely import constrained_delaunay_triangles
from shapely.geometry import LineString, Polygon
from shapely.geometry.polygon import orient


def clip(points, outline):
    """只在平面裁切，插点的 Z 按原三角形边插值，竖直面同样保留。"""
    for a, b in zip(outline[:-1], outline[1:]):
        if not points:
            break
        def side(p):
            return (b[0]-a[0])*(p[1]-a[1]) - (b[1]-a[1])*(p[0]-a[0])
        result = []
        previous = points[-1]
        d0 = side(previous)
        for current in points:
            d1 = side(current)
            if (d0 >= 0) != (d1 >= 0):
                result.append(previous + (current-previous) * (d0/(d0-d1)))
            if d1 >= 0:
                result.append(current)
            previous, d0 = current, d1
        points = result
    return points


def extract(source):
    records = json.loads((source / "NS23-公开记录.json").read_text())
    for name, expected in records["originalSha256"].items():
        if hashlib.sha256((source / name).read_bytes()).hexdigest() != expected:
            raise ValueError(f"公开三维原件摘要不符 {name}")
    gltf = json.loads((source / "I380172678704063A0.gltf").read_text())
    binary = (source / gltf["buffers"][0]["uri"]).read_bytes()
    footprint = Polygon(records["structure"]["geometry"]["rings"][0])
    if records["structure"]["attributes"]["STR_NO"] != "NS23" or not footprint.is_valid:
        raise ValueError("设施编号或范围错误")
    masks = [list(orient(t).exterior.coords) for t in constrained_delaunay_triangles(footprint).geoms]
    x, y = footprint.centroid.coords[0]
    z = records["routes"][0]["geometry"]["paths"][0][0][2]
    origin = np.array([x, y, z])
    ll = Transformer.from_crs(2326, 4326, always_xy=True)
    lon, lat = ll.transform(x, y)
    asset_root = gltf["nodes"][gltf["scenes"][gltf["scene"]]["nodes"][0]]
    transform = np.array(asset_root["matrix"]).reshape(4, 4).T
    vertices, faces, groups, indices = [], [], [], {}

    def accessor(i):
        a = gltf["accessors"][i]
        v = gltf["bufferViews"][a["bufferView"]]
        dtype = np.dtype({5121: "u1", 5123: "<u2", 5125: "<u4", 5126: "<f4"}[a["componentType"]])
        width = {"SCALAR": 1, "VEC3": 3}[a["type"]]
        return np.ndarray((a["count"], width), dtype, buffer=binary,
                          offset=v.get("byteOffset", 0) + a.get("byteOffset", 0),
                          strides=(v.get("byteStride", width*dtype.itemsize), dtype.itemsize))

    def index(point):
        key = tuple(round(float(v), 6) for v in point - origin)
        if key not in indices:
            indices[key] = len(vertices)
            vertices.append(key)
        return indices[key]

    for child in asset_root["children"]:
        for primitive in gltf["meshes"][gltf["nodes"][child]["mesh"]]["primitives"]:
            positions = accessor(primitive["attributes"]["POSITION"])
            world = np.column_stack((positions, np.ones(len(positions)))) @ transform.T
            grid = world[:, [0, 2, 1]].copy()
            grid[:, 1] *= -1  # glTF Y 向上，官方节点平移已含香港方格网坐标。
            for tri in accessor(primitive["indices"]).reshape(-1, 3):
                for mask in masks:
                    points = clip(list(grid[tri]), mask)
                    for k in range(1, len(points)-1):
                        a, b, c = points[0], points[k], points[k+1]
                        normal = np.cross(b-a, c-a)
                        norm = np.linalg.norm(normal)
                        if norm <= 1e-6:
                            continue
                        face = [index(v) for v in (a, b, c)]
                        if len(set(face)) != 3:
                            continue
                        # 只控制显示材质，不将摄影测绘表面认定为墙体或楼板。
                        horizontal = abs(normal[2]) > .65 * norm
                        upper = horizontal and float((a[2]+b[2]+c[2])/3 - z) > 1.5
                        groups.append("upper" if upper else "lower" if horizontal else "side")
                        faces.append(face)
    paths = []
    for r in records["routes"]:
        attr = r["attributes"]
        if attr["FeatureType"] != 4 or attr["LevelSource"] != 9:
            raise ValueError("行人线类型或高程来源与选用条件不符")
        for part in r["geometry"]["paths"]:
            cut = LineString(part).intersection(footprint)
            if cut.geom_type != "LineString" or cut.is_empty:
                raise ValueError("线与设施范围未能对应")
            paths.append({"routeId": attr["PedestrianRouteID"], "points": np.round(np.array(cut.coords)-origin, 6).tolist()})
    if set(groups) != {"upper", "lower", "side"} or len(paths) != 2:
        raise ValueError("实景表面或现场核查行人线缺失")
    return {"id": "NS23", "sheet": records["sheet"], "revisionDate": records["revisionDate"],
            "sourceModel": "I380172678704063A0", "gridOrigin": origin.tolist(), "lonLat": [lon, lat],
            "footprintAreaM2": footprint.area, "footprint": [[round(a-x, 6), round(b-y, 6), 0] for a,b in footprint.exterior.coords],
            "vertices": vertices, "faces": faces, "groups": groups, "routes": paths, "sources": records["sources"],
            "routeAccuracyM": records["surveyRouteAccuracyM"], "rawSha256": records["originalSha256"]}


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("source", type=Path)
    p.add_argument("output", type=Path)
    args = p.parse_args()
    args.output.write_text(json.dumps(extract(args.source), ensure_ascii=False, indent=2) + "\n")
