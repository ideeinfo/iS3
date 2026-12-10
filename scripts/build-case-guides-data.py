#!/usr/bin/env python3
"""用官方模型及同范围 GIS 资料生成三份可复现的配置包。"""

import argparse
import csv
import hashlib
import io
import json
from pathlib import Path
import zipfile

ROOT = Path(__file__).resolve().parents[1]
SAMPLES = ROOT / "samples"
FILES = SAMPLES / "files"
WEB = ROOT / "services/is3-web"
FRAMES = ["2026-11-16T08:15:00+08:00", "2026-11-16T08:30:00+08:00"]
MANIFEST_TYPE = "application/vnd.is3.result-manifest+json"
PROJECT_MARKER = "${projectId}"
ARCHIVE_PROJECTS = {"water": "PRJ-SHATIN", "bridge": "PRJ-BRIDGE", "energy": "PRJ-SIPING"}
BRIDGE_CASE = "01_桥梁监测官方案例"
CAMPUS_CASE = "02_建筑能耗官方案例"


def encode(value):
    return (json.dumps(value, ensure_ascii=False, indent=2) + "\n").encode()


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def digest(data):
    return hashlib.sha256(data).hexdigest()


def official_file(root, relative_path):
    manifest = read(root / "DATASET_MANIFEST.json")
    record = next((item for item in manifest["files"] if item["relativePath"] == relative_path), None)
    data = (root / relative_path).read_bytes()
    if not record or record["byteSize"] != len(data) or record["sha256"] != digest(data):
        raise ValueError(f"官方测试文件与清单不一致：{relative_path}")
    return data


def archive(files):
    output = io.BytesIO()
    with zipfile.ZipFile(output, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=8) as target:
        for filename, data in sorted(files.items()):
            info = zipfile.ZipInfo(filename, date_time=(2026, 11, 29, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            target.writestr(info, data)
    return output.getvalue()


def layer(asset, zh, en, role="interactive"):
    return {"id": asset.lower(), "assetId": asset, "version": "1", "role": role, "labelZh": zh, "labelEn": en}


def rule(op, threshold, color, text, tag):
    return {"op": op, "threshold": threshold, "color": color, "labelZh": text, "labelEn": text, "tagType": tag}


def dictionary(code, label, value=None, unit=None):
    field = lambda name, title, kind, tag: {"code": name, "name": title, "dataType": kind, "tag": tag}
    fields = [field("objectId", "对象编号", "string", "attr"), field("name", "对象名称", "string", "attr")]
    if value:
        fields = [field("deviceCode", "设备编号", "string", "ts_identity"),
                  field("sampledAt", "采集时间", "timestamp", "ts_time"),
                  dict(field(value, "监测量原值", "double", "ts_field"), unit=unit)]
    return {"dictCode": code, "version": "1", "kind": "timeseries" if value else "general",
            "label": label, "fields": fields}

def water_review(config, sample):
    official = read(FILES / "case-spatial/shatin/project-setup-registry.json")
    target = config["profile"]["registration"]
    target.update(primaryVersion="1", checkPoints=official["profile"]["registration"]["checkPoints"])
    config["registry"] = {**official["registry"], "importSample": sample}


def energy_datasets(config, asset):
    official = read(FILES / "case-spatial/siping/project-setup-datasets.json")
    config["objectDatasets"] = [dict(item, asset=asset) for item in official["objectDatasets"]]



def product_reference(product):
    rule = product["template"]
    return {**{key: value for key, value in product.items() if key != "template"},
            "templateRef": {key: rule[key] for key in ("templateId", "version")}}


class CasePack:
    def __init__(self, key, spatial, title, region, kind, field, source_unit, target_unit, factor, channel):
        self.key = key
        self.profile = {"caseId": key, "studioMode": "composite-model-studio", "sceneTitleZh": title[0],
                        "sceneTitleEn": title[1], "cockpitHintZh": "点选构件核对已接收的成果。",
                        "cockpitHintEn": "Select a component to inspect the collected results.",
                        "homePreview": {"mode": "gis-metrics", "kpiTitleZh": "空间基准", "kpiTitleEn": "Spatial reference"}}
        self.configuration = {"schemaVersion": 2, "profile": self.profile, "runs": []}
        self.source_setup = None
        self.files = {}
        self.assets = []
        self.metadata = {}
        self.site = spatial
        self.title = title
        self.region = region
        self.scope_kind = kind
        self.rows = [(region, "AREA-NEW-PROJECT", "area", title[0] + "计算区")]
        self.dictionary_code = f"guide_{key}_objects"
        self.product = {
            "productId": "GUIDE-" + key.upper() + "-DEVICE", "version": "1", "name": title[0] + "试采设备",
            "dictionaryCode": f"guide_{key}_observations", "topic": f"is3/guide/{key}",
            "template": {"templateId": "GUIDE-" + key.upper() + "-CONVERT", "version": "1", "field": field,
                         "sourceUnit": source_unit, "targetUnit": target_unit, "factor": factor, "offset": 0,
                         "timeField": "sampledAt"},
        }
        self.channel = channel
        self.points = {}
        self.telemetry = {}
        self.original_files = []

    def add(self, asset_id, filename, value, media="application/json", bind=False, *, version="1"):
        data = value if isinstance(value, bytes) else encode(value)
        meta = {"assetId": asset_id, "version": version, "mediaType": media, "sha256": digest(data)}
        self.assets.append(dict(meta, path=filename, **({"bindProject": True} if bind else {})))
        self.metadata[asset_id] = dict(meta, byteSize=len(data))
        self.files[filename] = data
        return {"assetId": asset_id, "version": version}

    def existing(self, asset_id, filename, media="application/json"):
        return self.add(asset_id, Path(filename).name, (FILES / filename).read_bytes(), media)

    def original(self, asset_id, filename, source, data, media):
        ref = self.add(asset_id, filename, data, media)
        self.original_files.append(dict(ref, name=source, bundlePath=filename, sha256=digest(data), byteSize=len(data)))
        return ref

    def geography(self, region, directory):
        seed = read(SAMPLES / "project-assets.json")[ARCHIVE_PROJECTS[self.key]]
        upgrades = seed.get("setupUpgrades", [seed["setupUpgrade"]] if "setupUpgrade" in seed else [])
        version = upgrades[-1]["to"] if upgrades else "1"
        entries = seed["scopedAssets"]
        setup = next(row for row in entries if row["assetId"] == "PROJECT-SETUP" and row["version"] == version)
        data = (FILES / setup["file"]).read_bytes()
        if len(data) != setup["byteSize"] or digest(data) != setup["sha256"]:
            raise ValueError(f"工程配置校验失败 {ARCHIVE_PROJECTS[self.key]} @ {version}")
        self.source_setup = json.loads(data)
        spatial = self.source_setup["geography"]
        self.configuration["geography"] = spatial
        self.add("GIS-SCENE", "gis-scene.json", dict(read(directory / "scene.json"), projectId=PROJECT_MARKER), bind=True)
        self.add("GIS-MAP", "orthophoto.webp", (directory / "orthophoto.webp").read_bytes(), "image/webp")
        for asset_id, path, media in [
            ("GIS-DEM", "elevation-source.tif", "image/tiff"),
            ("GIS-WHITE", "reference-buildings.glb", "model/gltf-binary"),
        ]:
            self.original(asset_id, path, path, (directory / path).read_bytes(), media)
        if region == "shatin":
            self.add("GIS-GLOBE", "globe.json", dict(read(directory / "globe.json"), projectId=PROJECT_MARKER), bind=True)
            self.add("GIS-AERIAL", "aerial-wgs84.webp", (directory / "aerial-wgs84.webp").read_bytes(), "image/webp")
        if regional := spatial.get("region"):
            refs = [item["asset"] for item in regional["imagery"]]
            if terrain := regional.get("terrain"):
                refs.append(terrain["asset"])
            for ref in refs:
                entry = next(row for row in entries if all(row[field] == value for field, value in ref.items()))
                data = (FILES / entry["file"]).read_bytes()
                if len(data) != entry["byteSize"] or digest(data) != entry["sha256"]:
                    raise ValueError(f"区域资产校验失败 {entry['assetId']} @ {entry['version']}")
                self.add(entry["assetId"], "region/" + Path(entry["file"]).name, data, entry["mediaType"],
                         version=entry["version"])

    def native_geography(self, directory, imagery, footprints):
        for asset_id, path, media in [
            ("GIS-NATIVE-IMAGE", imagery, "image/tiff"),
            ("GIS-NATIVE-FOOTPRINTS", footprints, "application/geo+json"),
        ]:
            self.original(asset_id, "gis-source/" + path, path, (directory / path).read_bytes(), media)

    def target(self, point, obj, component, device, raw, coordinate=None, times=None):
        self.points[point] = dict(objectId=obj, componentId=component, deviceId=device, raw=raw)
        if coordinate:
            e, n, u = coordinate
            self.points[point]["anchor"] = dict(e=e, n=n, u=u, crs=self.site["localCrs"])
        stamp = times or FRAMES
        messages = [dict(deviceId=device, channel=self.channel, seq=index + 1, sampledAt=time,
                         payload={self.product["template"]["field"]: value})
                    for index, (time, value) in enumerate(zip(stamp, raw if isinstance(raw, list) else [raw, raw]))]
        self.points[point]["raw"] = messages[0]["payload"][self.product["template"]["field"]]
        self.telemetry[f"telemetry/{device}.ndjson"] = b"".join(
            (json.dumps(frame, ensure_ascii=False) + "\n").encode() for frame in messages
        )

    def replay(self, run_id, result_id, manifest_file, frame_ids, model, parent=None, extra=()):
        document = read(SAMPLES / manifest_file)
        document.update(resultId=result_id, taskId="FILE-" + run_id, modelVersion=model + "-v1")
        if len(document["files"]) != len(frame_ids):
            raise ValueError("成果清单时次数与文件编号数量不符")
        for entry, asset_id in zip(document["files"], frame_ids):
            entry["file"] = self.metadata[asset_id]
        if document["indexKind"] == "node" and extra:
            document["index"]["mappingAsset"] = extra[0]
        manifest = self.add("MAN-" + run_id, "manifest-" + run_id + ".json", document, MANIFEST_TYPE)
        obj = document["objectId"]
        event_id = "EV-" + run_id
        run = {"runId": run_id, "eventId": event_id, "serviceId": "FILE-REPLAY", "serviceVersion": "1",
               "objectId": obj, "scenarioStart": FRAMES[0], "snapshotId": "SNAP-" + run_id, "inputs": [manifest, *extra]}
        if parent:
            run.update(parentRunId=parent[0], relation=parent[1], triggerTime=FRAMES[1])
        self.configuration["runs"].append({
            "key": run_id, "result": result_id, "body": run,
            "event": {"eventId": event_id, "objectId": obj, "sourceTime": FRAMES[0],
                      "source": "manual", "summary": self.title[0] + "成果复演"},
        })

    def offline(self, run_id, manifest_id, node_name, key, sample, valid_until):
        plan = next(item for item in self.configuration["runs"] if item["body"]["runId"] == run_id)
        body = plan["body"]
        entry = next(item for item in self.assets if item["assetId"] == manifest_id)
        manifest = json.loads(self.files[entry["path"]])
        manifest.update(resultId="LOCAL-RESULT-" + key, taskId="LOCAL-TASK-" + key)
        files = {(row["file"]["assetId"], row["file"]["version"]): row["file"] for row in manifest["files"]}
        file_refs = [{"assetId": asset_id, "version": version} for asset_id, version in files]
        carried = {(ref["assetId"], ref["version"]): ref for ref in [*file_refs, *body["inputs"]]}
        self.configuration.setdefault("workflows", {})["offline"] = {
            "prepare": {"originNode": node_name, "scope": [body["objectId"]], "assetRefs": list(carried.values()),
                        "allowedServices": [body["serviceId"] + "@" + body["serviceVersion"]], "validUntil": valid_until},
            "transfer": {"batchId": "SYNC-" + key, "originNode": node_name, "runId": "LOCAL-RUN-" + key,
                         "assetRefs": file_refs, "files": list(files.values()), "eventId": body["eventId"],
                         "objectId": body["objectId"], "serviceId": body["serviceId"], "serviceVersion": body["serviceVersion"],
                         "snapshotId": "LOCAL-SNAP-" + key, "resultManifest": manifest},
            "sample": sample, "localResultId": plan["result"]}

    def blueprint(self, scene, key):
        self.configuration.setdefault("workflows", {})["blueprint"] = {
            "blueprintId": "BP-" + key, "version": "1", "intentSummary": self.title[0],
            "mcpSources": ["is3_config_mcp"], "dictionaries": [], "modelJobs": [], "iotTasks": [],
            "twinGroups": [], "sceneDraft": scene, "needsHumanConfirm": []}

    def finish(self, main_model, binding_model, colors, license_notes, check, *, iot_options=None):
        self.profile["colorRules"] = colors
        self.configuration["iot"] = {"productId": self.product["productId"], "channel": self.channel,
                                     "sampledAt": FRAMES[0], "modelAsset": {"assetId": binding_model, "version": "1"},
                                     "points": self.points, "rules": [
                                         {"operator": item["op"], "threshold": item["threshold"], "color": item["color"],
                                          "alarmLevel": {"danger": "High", "warning": "Medium"}.get(item["tagType"], "Normal")}
                                         for item in colors]}
        if self.source_setup:
            source_iot = self.source_setup.get("iot", {})
            for field in ("gatewayId", "signal"):
                if field in source_iot:
                    self.configuration["iot"][field] = source_iot[field]
            time_zone = self.source_setup.get("comparison", {}).get("timeZone")
            if time_zone and "comparison" in self.configuration:
                self.configuration["comparison"]["timeZone"] = time_zone
        self.configuration["iot"].update(iot_options or {})
        registration = self.profile["registration"]
        registration["primaryVersion"] = self.metadata[registration["primaryAssetId"]]["version"]
        registered = dict.fromkeys((item["body"]["serviceId"], item["body"]["serviceVersion"])
                                   for item in self.configuration["runs"])
        self.configuration["services"] = [{"serviceId": service, "serviceVersion": version} for service, version in registered]
        self.configuration["twin"] = {"group": "GUIDE-" + self.key.upper() + "-TWINS",
                                      "template": "GUIDE-" + self.key.upper() + "-TWIN",
                                      "model": main_model, "dictionary": self.dictionary_code,
                                      "telemetry": self.product["dictionaryCode"], "result": self.configuration["runs"][0]["result"],
                                      "kind": self.scope_kind, "zh": self.title[0] + "孪生组", "en": self.title[1] + " twins"}
        self.add("PROJECT-SETUP", "project-setup.json", self.configuration)
        self.files["assets.json"] = encode({"schemaVersion": 1, "assets": self.assets})
        registry = io.StringIO()
        writer = csv.writer(registry, lineterminator="\n")
        writer.writerow(["rowNo", "objectId", "parentId", "kind", "name"])
        writer.writerows((index, *row) for index, row in enumerate(self.rows, 2))
        unpacked_assets = {f"assets/{path}": data for path, data in self.files.items() if path != "manifest.json"}
        return {
            "01-project.json": encode(dict(self.site, caseId=self.key, name=self.title[0], nameEn=self.title[1])),
            **unpacked_assets,
            "02-assets.zip": archive(self.files),
            "03-dictionary-main.json": encode(dictionary(self.dictionary_code, self.title[0] + "对象字典")),
            "04-dictionary-telemetry.json": encode(dictionary(self.product["dictionaryCode"], self.title[0] + "感知字典",
                                                              self.product["template"]["field"], self.product["template"]["sourceUnit"])),
            "05-registry.csv": registry.getvalue().encode("utf-8-sig"),
            "06-template.json": encode(self.product["template"]),
            "06-product.json": encode(product_reference(self.product)),
            "07-checks.json": encode(check),
            "08-source-inventory.json": encode({"schemaVersion": 1, "sources": self.original_files}),
            "README.txt": (
                "【iS3 V22 案例配置数据包使用说明】\n"
                "1. 新建工程：在「时空基座 → 项目管理」按 01-project.json 创建项目并记录根区域编号。\n"
                "2. 逐个上传模型与文件（推荐主路径）：\n"
                "   - 在「时空基座 → 底图与模型」点击「+ 上传三维模型 / 3D Tiles」，逐个上传 assets/models/ 中的模型文件。\n"
                "   - 在「数据基座 → 文件与数据管理」点击「+ 上传项目文件」，逐个上传 assets/ 中的正射影像、地形高程与 project-setup.json（系统自动识别文件类型、编号与递增版本）。\n"
                "   - （可选快速测试）如需一键导入整套示例数据，可在「数据基座 → 文件与数据管理」点击「更多操作」→「导入示例数据包 (ZIP)」上传 02-assets.zip。\n"
                "3. 字典与台账：在「数据基座 → 项目数据字典」导入 03/04 字典 JSON；将 05-registry.csv 中 AREA-NEW-PROJECT 替换为新建工程根区域编号后，在「数据基座 → 工程对象」批量导入。\n"
                "4. 物联接入：在「物联基座 → 物联产品」先按 06-template.json 发布换算模板，再按 06-product.json 登记产品，随后在「设备管理」「测点绑定」「物联任务」「数据查看」完成试采与回读。\n"
                "5. 数字孪生：在「数字孪生 → 孪生体配置」「场景视图配置」「综合态势」完成装配、核值发布与模拟播放。\n"
                "6. 校验清单：07-checks.json 列出核对值；08-source-inventory.json 与 资料来源及许可.md 说明原始文件 SHA-256 与数据许可。\n"
            ).encode("utf-8"),
            "资料来源及许可.md": license_notes,
            **self.telemetry,
        }


def water(native_root):
    case = CasePack("water", {"originLon": 114.1917, "originLat": 22.3819, "localCrs": "DEMO-ENU",
                             "verticalDatum": "DEMO-Z", "cellSizeM": 5}, ("香港沙田防洪", "Sha Tin flood protection"),
                    "AREA-01", "entrance", "depth_mm", "mm", "m", .001, "h")
    directory = FILES / "case-spatial" / "shatin"
    case.geography("shatin", directory)
    notes = (directory / "来源及许可.md").read_bytes()
    facility = case.source_setup["profile"]["surveyedFacility"]
    case.profile["surveyedFacility"] = facility
    for asset_id, filename, media in [
        (facility["model"]["assetId"], "ns23.glb", "model/gltf-binary"),
        ("SHATIN-NS23-IFC", "ns23.ifc", "application/x-step"),
        ("SHATIN-NS23-SOURCES", "sources.json", "application/json"),
    ]:
        content = (FILES / "case-spatial/shatin/ns23" / filename).read_bytes()
        case.original(asset_id, "ns23/" + filename, "NS23 / " + filename, content, media)
    case.add(facility["replay"]["assetId"], "ns23/replay.json", (FILES / "case-spatial/shatin/ns23/replay.json").read_bytes())
    native = native_root / "01-沙田"
    case.native_geography(native, "sentinel2-truecolor.tif", "shatin-landsd-building-1200m.geojson")
    dtm = "shatin-landsd-dtm-5m.asc"
    case.original("GIS-DTM-ASC", "gis-source/" + dtm, dtm, (native / dtm).read_bytes(), "text/plain")
    notes += ("\n## 工程模型\n\n沙田三维环境使用香港地政总署建筑轮廓生成的 LOD1 模型及航空影像。"
              "北入口 glTF 用于模拟核值。独立设施 NS23 使用路政署隧道边界、地政总署单体三维测绘表面及现场核查行人线，"
              "米制方格网 EPSG:2326，高程 HKPD。来源、精度和原件摘要见 ns23/sources.json。"
              "NS23 分区积水采用测绘边界与假设的来水、排水条件计算。ns23/replay.json 记录情景参数、10 个时次和水量平衡。\n").encode()
    case.rows += [("FAC-001", "AREA-01", "facility", "地下通道"), ("ENT-01", "FAC-001", "entrance", "北入口"),
                  ("PT-01", "ENT-01", "point", "北入口水尺"), ("PT-02", "ENT-01", "point", "备用水尺"),
                  (facility["id"], "AREA-01", "facility", "大涌桥路行人隧道")]
    model = case.existing("MODEL-ENTRANCE", "display-shatin.gltf", "model/gltf+json")
    raw = {k: case.existing(k, fn, media) for k, fn, media in [
        ("TERRAIN-WATER", "terrain.json", "application/json"), ("RAIN-LOCAL", "rain.json", "application/json"),
        ("DRAIN-LOCAL", "drainage.json", "application/json"), ("BOUND-LOCAL", "boundary.json", "application/json"),
        ("ROOM-LOCAL", "interior.json", "application/json"), ("DEPTH-0815", "depth-0815.asc", "text/plain"),
        ("DEPTH-0830", "depth-0830.asc", "text/plain"), ("INDOOR-CURVE", "inside-curve.json", "application/json"),
    ]}
    case.replay("WATER-BASE", "WATER-REGION-OUT", "example-manifest.json", ["DEPTH-0815", "DEPTH-0830"],
                model["assetId"], extra=[raw[k] for k in ["TERRAIN-WATER", "RAIN-LOCAL", "DRAIN-LOCAL"]])
    case.replay("WATER-INDOOR", "WATER-INDOOR-OUT", "manifest-interior.json", ["INDOOR-CURVE"] * 2,
                model["assetId"], parent=("WATER-BASE", "secondary"), extra=[raw["BOUND-LOCAL"], raw["ROOM-LOCAL"]])
    scene = read(WEB / "src/views/scenes/northScene.json")
    scene.update(sceneId="FLOOD-SCENE", model=model)
    scene["layerBindings"][0]["asset"] = model
    scene["layerBindings"][1]["resultId"] = "WATER-REGION-OUT"
    case.configuration["flood"] = {"scene": scene, "terrain": raw["TERRAIN-WATER"], "runId": "WATER-BASE",
                                   "resultId": "WATER-REGION-OUT", "pointId": "PT-01", "times": FRAMES,
                                   "replay": case.source_setup["flood"]["replay"],
                                   "sourceFrames": [raw["DEPTH-0815"], raw["DEPTH-0830"]],
                                   "probes": [
                                       dict(e=e, n=n, inTile=tile) for e, n, tile in [(267.6,-295,True), (267.4,-295,True),
                                       (270,-292.6,True), (270,-292.4,True), (-1630,1120,False), (-1630,-295,False)]
                                   ]}
    case.profile.update(studioMode="cesium-flood-gate", registration={
        "primaryAssetId": model["assetId"], "isolateIds": ["ENT-01"], "labelZh": "北入口构件",
        "labelEn": "Entrance component", "supportsBuiltinJob": True}, modelLayers=[
        dict(layer(model["assetId"], "地下通道入口", "Underpass entrance"), isolateIds=["ENT-01"])],
        homePreview={"mode": "raster-grid", "kpiTitleZh": "北入口外水位", "kpiTitleEn": "Entrance water level"})
    case.target("PT-01", "ENT-01", "BIM-ENT-NORTH-01", "GAUGE-A", [120, None], (270,-295,3.4))
    case.target("PT-02", "ENT-01", "BIM-ENT-NORTH-01", "GAUGE-B", [100, 130], (272,-295,3.4))
    duty = read(FILES / "case-spatial/shatin/project-setup-duty.json")["workflows"]["duty"]
    regional, indoor = case.configuration["runs"]
    duty["triage"].update(runId=regional["body"]["runId"], resultId=regional["result"])
    duty["triage"]["section"].update(childRequest=indoor["body"], childResultId=indoor["result"])
    duty["query"].update(eventId=regional["body"]["eventId"], resultId=regional["result"])
    duty["publication"].update(eventId=regional["body"]["eventId"])
    duty["mapAsset"] = case.existing("DUTY-MAP", "case-spatial/shatin/duty-map.json")
    case.add("PROOF", "duty/terminal-proof.json", (FILES / "terminal-proof.json").read_bytes())
    case.configuration.setdefault("workflows", {})["duty"] = duty
    case.blueprint({**scene, "sceneId": "GUIDE-SHATIN-REVIEW"}, "GUIDE-WATER")
    water_review(case.configuration, case.existing("REGISTRY-REVIEW", "case-spatial/shatin/registry-review.csv", "text/csv"))
    return case.finish(model["assetId"], model["assetId"],
                       [rule(">=", .30, "#ff2828", "≥ 0.30 m", "danger"), rule(">=", .15, "#ffa500", "≥ 0.15 m", "warning"),
                        rule("<", .15, "#00b45a", "< 0.15 m", "success")], notes,
                       {"object": "ENT-01", "depthM": [.14, .31], "reportedM": .12, "grid": [284,381],
                        "outsideLevelM": [3.34,3.51], "indoorM": [0,.025]})


def bridge(official_root, native_root):
    case = CasePack("bridge", {"originLon": 121.5, "originLat": 31.28, "localCrs": "ENU", "verticalDatum": "LOCAL-Z"},
                    ("城市桥梁监测", "Urban bridge monitoring"), "BRG-01", "component", "crack_mm", "mm", "mm", 1, "crack")
    directory = FILES / "case-spatial" / "bridge"
    case.geography("bridge", directory)
    notes = (directory / "来源及许可.md").read_bytes()
    case.native_geography(native_root / "02-桥梁示范坐标", "bridge-sentinel2-rgb-10m-utm51n.tif",
                          "bridge-white-footprints.geojson")
    notes += ("\n## 工程模型\n\n桥梁主体和裂缝测点使用 [iS3 桥梁监测官方案例](https://doc.is3.net.cn/use/bridge/) 的原始 FBX。"
              "案例基准位于虚拟测试位置（121.50° E，31.28° N），背景 GIS 为该位置的公开空间资料。"
              "display-bridge.gltf 是节点复演及孪生登记使用的中跨辅助构件。\n").encode()
    case.rows.append(("SPAN-01", "BRG-01", "component", "中跨梁段"))
    case.existing("MODEL-BRIDGE", "display-bridge.gltf", "model/gltf+json")
    for asset_id, source, filename in [("MODEL-BRIDGE-ORIGINAL", "桥梁.fbx", "bridge-structure.fbx"),
                                        ("MODEL-GAUGES", "裂缝监测点.FBX", "bridge-crack-gauges.fbx")]:
        case.original(asset_id, "models/" + filename, source, official_file(official_root, f"{BRIDGE_CASE}/{source}"),
                      "application/octet-stream")
    baseline = case.existing("NODE-VALUES", "bridge-values.json")
    mesh = case.existing("MESH-INPUT", "mesh-bridge.json")
    case.existing("CRACK-VALUES", "bridge-crack-metrics.json")
    changed = read(FILES / "bridge-values.json")
    changed["frames"] = [[FRAMES[0], .0018], [FRAMES[1], .0028]]
    case.add("NODE-RECOMPUTE", "bridge-recompute.json", changed)
    case.replay("BRIDGE-CRACK", "CRACK-OBS", "manifest-crack.json", ["CRACK-VALUES"], "MODEL-GAUGES")
    case.replay("BRIDGE-FEM", "FEM-BASE", "manifest-bridge.json", ["NODE-VALUES"] * 2, "MODEL-BRIDGE", extra=[mesh])
    case.replay("BRIDGE-FEM-2", "FEM-SECOND", "manifest-bridge.json", ["NODE-RECOMPUTE"] * 2, "MODEL-BRIDGE",
                parent=("BRIDGE-FEM", "recompute"), extra=[mesh])
    case.configuration["comparison"] = {"originalRunId": "BRIDGE-FEM", "derivedRunId": "BRIDGE-FEM-2", "node": 128}
    items = []
    for object_id, value in zip(["C01", "C02", "C03", "C04"], [.14, .05, .08, .11]):
        case.rows.append((object_id, "SPAN-01", "point", "裂缝测点 " + object_id))
        case.target(object_id, object_id, object_id, "GAUGE-" + object_id, value)
        items.append({"id": object_id, "zh": "裂缝测点 " + object_id, "en": "Crack gauge " + object_id})
    case.profile.update(registration={"primaryAssetId": "MODEL-BRIDGE", "labelZh": "桥梁合模", "labelEn": "Bridge composite",
                                      "supportsBuiltinJob": True, "supportsCompositePreview": True}, modelLayers=[
        layer("MODEL-BRIDGE-ORIGINAL", "原始桥梁主体", "Original bridge structure", "reference"),
        layer("MODEL-GAUGES", "裂缝监测点", "Crack gauges")], resultBinding={"resultId": "CRACK-OBS", "metricLabelZh": "裂缝宽度",
            "metricLabelEn": "Crack width", "unit": "mm", "decimals": 2, "objects": items},
        homePreview={"mode":"gis-metrics","kpiTitleZh":"桥梁节点位移","kpiTitleEn":"Bridge node displacement",
                     "timeSeriesAsset": baseline, "timeSeriesLabelZh":"节点 128", "timeSeriesLabelEn":"Node 128",
                     "timeSeriesUnit":"mm","timeSeriesScale":1000})
    case.offline("BRIDGE-FEM", "MAN-BRIDGE-FEM", "SPAN-ROVER", "SPAN-CHECK", {"node":128}, "2026-11-17T08:00:00+08:00")
    return case.finish("MODEL-BRIDGE", "MODEL-GAUGES",
        [rule(">", .10, "#D93026", "> 0.10 mm", "danger"), rule("<=", .10, "#1E8E3E", "≤ 0.10 mm", "success")], notes,
        {"crackMm": [.14,.05,.08,.11],"node":128,"nodeMm":[2,3.2],"secondRunMm":[1.8,2.8]})


def campus_source_notes(directory):
    rasters = read(directory / "raster-sources.json")
    scene = read(directory / "scene.json")
    footprints = read(directory / "siping-osm-buildings.geojson")
    native = {item["filename"]: item for item in rasters["rasters"]}
    dem, image = native["siping-dsm.tif"], native["siping-ortho-native.tif"]
    grid = scene["grid"]
    return f"""# 四平路建筑能耗案例的空间资料

## 模型与显示范围

工程原点（东经、北纬）为 {scene['originLonLat']}。影像和地形的 WGS84 显示范围按西、南、东、北为 {rasters['boundsWgs84']}。投影视口宽 {scene['widthM']} m、高 {scene['heightM']} m。原始栅格的像元边界与仿射变换见 02-assets.zip 中的 gis-source/raster-sources.json。

## 地表高程

elevation-source.tif 取自 Copernicus GLO-30 原始裁片 {dem['filename']}，{dem['width']} 列 × {dem['height']} 行，水平坐标系 {dem['crs']}，垂直基准 EGM2008 正高，单位为米。gis-scene.json 的显示网格为 {grid['cols']} 列 × {grid['rows']} 行。工程核值使用 LOCAL-Z。

> produced using Copernicus WorldDEM-30 © DLR e.V. 2010-2014 and © Airbus Defence and Space GmbH 2014-2018 provided under COPERNICUS by the European Union and ESA; all rights reserved.

依法或依授权负责 Copernicus 计划的组织对 Copernicus WorldDEM-30 的任何使用不承担责任。[高程来源]({dem['source']}) · [产品说明](https://doi.org/10.5270/esa-c5d3d65) · [许可](https://documentation.dataspace.copernicus.eu/APIs/SentinelHub/Data/DEM/resources/license/License-COPDEM-30.pdf)

## 正射影像

gis-source/{image['filename']} 为 Sentinel-2 L2A 真彩色裁片，{image['width']} 列 × {image['height']} 行，坐标系 {image['crs']}。产品编号为 {rasters['scene']}。orthophoto.webp 用于场景显示。Contains modified Copernicus Sentinel data 2026。[影像来源]({image['source']}) · [许可](https://cds.climate.copernicus.eu/licences/ec-sentinel)

## 建筑轮廓

gis-source/siping-osm-buildings.geojson 保留 {len(footprints['features'])} 个要素，WGS84 范围为 {footprints['bbox']}。reference-buildings.glb 是建筑背景参考模型。显示与再分发时保留 {footprints['attribution']} 署名，衍生数据库按适用的 ODbL 1.0 条款分发。[版权与署名](https://www.openstreetmap.org/copyright) · [ODbL 1.0]({footprints['license']})
""".encode()


def energy(official_root, prepared_directory, campus_gltf):
    lon, lat = read(prepared_directory / "scene.json")["originLonLat"]
    case = CasePack("energy", {"originLon": lon, "originLat": lat, "localCrs": "ENU", "verticalDatum": "LOCAL-Z"},
                    ("四平路建筑能耗", "Siping campus building energy"), "AREA-SPL", "facility", "electricity_kwh", "kWh", "kWh", 1, "electricity")
    case.geography("siping", prepared_directory)
    notes = campus_source_notes(prepared_directory)
    case.native_geography(prepared_directory, "siping-ortho-native.tif", "siping-osm-buildings.geojson")
    case.files["gis-source/raster-sources.json"] = (prepared_directory / "raster-sources.json").read_bytes()
    notes += ("\n## 工程模型\n\n四栋建筑使用 [iS3 建筑能耗官方案例](https://doc.is3.net.cn/use/building_electricity/) 的原始 FBX。"
              "campus-buildings.gltf 使用该 FBX 的原始几何转换，用于发布和装配孪生组。\n").encode()
    buildings = [("SPL_088", "衷和楼", "Zhonghe Building", 423.39),
                 ("SPL_092", "北楼", "North Building", 220.25),
                 ("SPL_093", "图书馆", "Library", 276.75),
                 ("SPL_094", "南楼", "South Building", 224.73)]
    source = "四平路建筑.FBX"
    original = official_file(official_root, f"{CAMPUS_CASE}/{source}")
    case.original("MODEL-CAMPUS-ORIGINAL", "models/siping-buildings.fbx", source, original, "application/octet-stream")
    converted = campus_gltf.read_bytes()
    provenance = json.loads(converted)["asset"]["extras"]
    if provenance["sourceSha256"] != digest(original):
        raise ValueError("四平路 glTF 的源模型摘要与原始 FBX 不一致")
    case.add("MODEL-CAMPUS", "models/campus-buildings.gltf", converted, "model/gltf+json")
    bounds = provenance["normalizedBounds"]
    # 合模视口会把模型包围盒居中，GIS 同步平移才能保留地理原点。
    case.profile["gisPlacement"] = {"offsetM": [-(bounds["min"][axis] + bounds["max"][axis]) / 2 for axis in (0, 2)]}
    case.existing("ENERGY-VALUES", "building-energy-metrics.json")
    energy_datasets(case.configuration, case.existing("BUILDING-HISTORY", "case-spatial/siping/building-electricity-history.json"))
    case.replay("CAMPUS-ENERGY", "CAMPUS-INTENSITY", "manifest-energy.json", ["ENERGY-VALUES"], "MODEL-CAMPUS")
    objects = []
    for code, name, en, value in buildings:
        point = "METER-" + code
        case.rows += [(code, "AREA-SPL", "facility", name), (point, code, "point", name + "电表")]
        case.target(point, code, code, "POWER-" + code, value)
        objects.append({"id": code, "zh":name, "en":en, "testIdPrefix":"p17-building-"})
    case.profile.update(registration={"primaryAssetId":"MODEL-CAMPUS","labelZh":"四栋建筑",
        "labelEn":"Four campus buildings","supportsBuiltinJob":True},
        modelLayers=[layer("MODEL-CAMPUS-ORIGINAL","四平路原始建筑","Original Siping campus buildings")],
        resultBinding={"resultId":"CAMPUS-INTENSITY","metricLabelZh":"能耗强度","metricLabelEn":"Energy intensity",
                       "unit":"kWh/m²","decimals":1,"showExactColor":True,"objects":objects})
    return case.finish("MODEL-CAMPUS","MODEL-CAMPUS-ORIGINAL",[
        rule("<",85,"rgb(0,255,0)","< 85","success"), rule("<",100,"rgb(0,0,255)","85–< 100","primary"),
        rule("<",150,"rgb(255,0,0)","100–< 150","danger")], notes, {"intensityKwhM2":[80,92,110,93]})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True, help="离线 ZIP 归档目录")
    parser.add_argument("--official-root", type=Path, required=True, help="三案例原始测试数据集目录")
    parser.add_argument("--native-gis-root", type=Path, required=True, help="原始公开 GIS 资料目录")
    parser.add_argument("--siping-gis", type=Path, required=True, help="覆盖原模型范围的四平路 GIS 资料目录")
    parser.add_argument("--campus-gltf", type=Path, required=True, help="由四平路原始 FBX 转换的发布模型")
    parser.add_argument("--staging-only", action="store_true", help="输出待验收资料包及目录")
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    registry_file = SAMPLES / "project-assets.json"
    registry = read(registry_file)
    if not args.staging_only:
        (FILES / "case-guides").mkdir(exist_ok=True)
    inventory = {}
    packs = {
        "water": water(args.native_gis_root),
        "bridge": bridge(args.official_root, args.native_gis_root),
        "energy": energy(args.official_root, args.siping_gis, args.campus_gltf),
    }
    for name, pack in packs.items():
        data = archive(pack)
        filename = "is3-" + name + "-configuration.zip"
        sha = digest(data)
        project_id = ARCHIVE_PROJECTS[name]
        entry = {
            "assetId": f"CASE-GUIDE-{name.upper()}", "version": f"3-{sha[:12]}",
            "file": f"case-guides/is3-{name}-{sha[:12]}.zip", "mediaType": "application/zip",
            "byteSize": len(data), "sha256": sha,
        }
        (args.output / filename).write_bytes(data)
        if not args.staging_only:
            destination = FILES / entry["file"]
            if destination.exists() and destination.read_bytes() != data:
                raise ValueError(f"归档路径已存在不同内容 {destination.name}")
            destination.write_bytes(data)
            scoped = registry[project_id]["scopedAssets"]
            existing = next((row for row in scoped if row["assetId"] == entry["assetId"] and row["version"] == entry["version"]), None)
            if existing and existing != entry:
                raise ValueError(f"归档版本已登记不同文件 {entry['assetId']} @ {entry['version']}")
            if not existing:
                scoped.append(entry)
        inventory[name] = {"filename": filename, "projectId": project_id, **entry}
        print(name, len(data), sha)
    if not args.staging_only:
        registry_file.write_bytes(encode(registry))
    (args.output / "downloads.json").write_bytes(encode(inventory))


if __name__ == "__main__":
    main()

