"""Build a v2 migration preview from an active revision, its catalog and observed settings."""

import argparse
import copy
import hashlib
import json
from pathlib import Path


WORKSPACE = Path(__file__).resolve().parent.parent
ADAPTER_CATALOG = WORKSPACE / "services/is3-analysis-worker/legacy/app/fixture-adapters.json"


def load(path):
    return json.loads(path.read_text(encoding="utf-8"))


def reference(asset_id, version):
    return {"assetId": asset_id, "version": version}


def build_preview(source, assets, adapters, evidence=None):
    if source.get("schemaVersion") not in (1, 2):
        raise ValueError("只支持结构版本 1 和 2")
    proposed = copy.deepcopy(source)
    changes = []
    review = []
    evidence = evidence or {}
    observed = evidence.get("observed", {})
    versions = {}
    for item in assets:
        versions.setdefault(item["assetId"], set()).add(item["version"])
    registered = {(asset, version) for asset, choices in versions.items() for version in choices}

    def set_field(target, key, value, path, basis):
        previous = target.get(key)
        if previous == value:
            return
        target[key] = value
        changes.append({"field": path, "previous": previous, "value": value, "basis": basis})

    def remove_field(target, key, field, basis):
        if key in target:
            changes.append({"field": field, "previous": target.pop(key), "removed": True, "basis": basis})

    def declared_value(field, required=True):
        entry = observed.get(field, {})
        if entry.get("source") and "value" in entry:
            return entry["value"], entry["source"]
        if required:
            review.append({"field": field, "reason": "缺少原修订运行依据或迁移确认值"})
        return None, None

    def select_ref(asset_id, candidates, field):
        known = versions.get(asset_id, set())
        declared = {item["version"] for item in candidates
                    if item.get("assetId") == asset_id and item.get("version")}
        chosen = declared or known
        if len(chosen) == 1 and chosen <= known:
            return reference(asset_id, next(iter(chosen)))
        reason = "工程目录存在多个候选版本" if len(chosen) > 1 else "引用版本在工程目录中不可用"
        review.append({"field": field, "reason": reason, "assetId": asset_id,
                       "declared": sorted(declared), "registered": sorted(known)})
        return None

    set_field(proposed, "schemaVersion", 2, "schemaVersion", "显式工程配置")
    profile = proposed["profile"]
    inventory = proposed.get("referencedAssets", [])
    for index, layer in enumerate(profile["modelLayers"]):
        if not layer.get("version"):
            field = f"profile.modelLayers[{index}].version"
            ref = select_ref(layer["assetId"], inventory, field)
            if ref:
                set_field(layer, "version", ref["version"], field, "工程登记资产")
    registration = profile["registration"]
    if registration.get("primaryAssetId") and not registration.get("primaryVersion"):
        authored = [layer for layer in profile["modelLayers"] if layer["assetId"] == registration["primaryAssetId"]]
        ref = select_ref(registration["primaryAssetId"], authored or inventory, "profile.registration.primaryVersion")
        if ref:
            set_field(registration, "primaryVersion", ref["version"], "profile.registration.primaryVersion",
                      "模型图层及工程登记资产")

    home = profile["homePreview"]
    if home.get("timeSeriesAssetId") and not home.get("timeSeriesAsset"):
        field = "profile.homePreview.timeSeriesAsset"
        ref = select_ref(home["timeSeriesAssetId"], inventory, field)
        if ref:
            set_field(home, "timeSeriesAsset", ref, field, "工程登记时序资产")
    if home.get("timeSeriesAsset"):
        remove_field(home, "timeSeriesAssetId", "profile.homePreview.timeSeriesAssetId", "时序已锁定资产和版本")

    flood = proposed.get("flood")
    if flood and "replay" not in flood:
        policy, basis = declared_value("flood.replay")
        if policy is not None:
            set_field(flood, "replay", policy, "flood.replay", basis)

    iot = proposed.get("iot")
    if iot and proposed.get("capabilities", {}).get("iot") is not False and not iot.get("gatewayId"):
        gateways = {binding["gatewayId"] for binding in evidence.get("bindings", []) if binding.get("gatewayId")}
        if len(gateways) == 1:
            set_field(iot, "gatewayId", next(iter(gateways)), "iot.gatewayId", "原工程绑定快照")
        else:
            gateway, basis = declared_value("iot.gatewayId")
            if gateway is not None:
                set_field(iot, "gatewayId", gateway, "iot.gatewayId", basis)
    if iot and "signal" not in iot:
        signal, basis = declared_value("iot.signal", required=False)
        if signal is not None:
            set_field(iot, "signal", signal, "iot.signal", basis)
    comparison = proposed.get("comparison")
    if comparison and "timeZone" not in comparison:
        zone, basis = declared_value("comparison.timeZone", required=False)
        if zone is not None:
            set_field(comparison, "timeZone", zone, "comparison.timeZone", basis)

    if source["schemaVersion"] == 1 and "geography" not in proposed \
            and proposed.get("capabilities", {}).get("scene") is not False \
            and (flood or {"GIS-SCENE", "GIS-MAP"} & versions.keys()):
        geography = {}
        for field, asset in (("scene", "GIS-SCENE"), ("image", "GIS-MAP")):
            ref = select_ref(asset, inventory, "geography." + field)
            if ref:
                geography[field] = ref
        sources = [select_ref(asset, inventory, "geography.sources") for asset in ("GIS-DEM", "GIS-WHITE")
                   if asset in versions]
        geography["sources"] = [ref for ref in sources if ref]
        if flood and "GIS-GLOBE" in versions:
            globe = select_ref("GIS-GLOBE", inventory, "geography.globe")
            if globe:
                geography["globe"] = globe
        if "scene" in geography and "image" in geography:
            set_field(proposed, "geography", geography, "geography", "工程登记底图和地理清单")

    geography = proposed.get("geography")
    if geography:
        region_needed = "regionalBasemap" in geography or (
            source["schemaVersion"] == 1 and bool(flood) and not source.get("geography"))
        for key in ("region", "overview", "attribution", "viewpointZh", "viewpointEn", "boundaryZh", "boundaryEn"):
            field = "geography." + key
            if key not in geography:
                value, basis = declared_value(field, required=region_needed and key in ("region", "overview"))
                if value is not None:
                    set_field(geography, key, value, field, basis)
        if geography.get("region"):
            remove_field(geography, "regionalBasemap", "geography.regionalBasemap", "区域影像已登记为受控资产")

    facility = profile.get("surveyedFacility")
    if "surveyedFacility" in profile and (not isinstance(facility, dict) or not isinstance(facility.get("anchor"), dict)):
        raise ValueError("profile.surveyedFacility.anchor 缺失，请提供显式的设施坐标、高程和基准")

    services = {}
    results = {(row["runId"], row["resultId"]): row["manifest"] for row in evidence.get("results", [])}
    for index, plan in enumerate(proposed["runs"]):
        body = plan["body"]
        service = (body["serviceId"], body["serviceVersion"])
        services[service] = {"serviceId": service[0], "serviceVersion": service[1]}
        if service[0] == "FILE-REPLAY" or plan.get("outputAssets") or plan.get("outputRoles"):
            continue
        field = f"runs[{index}].outputAssets"
        manifest = results.get((body["runId"], plan["result"]))
        basis = "原工程成果清单"
        if manifest is None and service in adapters:
            manifest = load(WORKSPACE / "samples" / adapters[service]["manifest"])
            basis = "已登记算子版本的成果契约"
        if manifest is None:
            review.append({"field": field, "reason": "没有该服务版本的输出清单"})
            continue
        required = {(frame["file"]["assetId"], frame["file"]["version"]) for frame in manifest["files"]}
        missing = sorted(required - registered)
        if missing:
            review.append({"field": field, "reason": "算子输出角色需要人工核对",
                           "references": [reference(*item) for item in missing]})
            continue
        set_field(plan, "outputAssets", [reference(*item) for item in sorted(required)], field, basis)
    if "services" not in proposed:
        set_field(proposed, "services", list(services.values()), "services", "原修订运行及其服务版本")
    return proposed, changes, review


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path, help="同一工程导出的 PROJECT-SETUP JSON")
    parser.add_argument("assets", type=Path, help="同一工程已授权资产目录 JSON 数组")
    parser.add_argument("output", type=Path, help="预览 JSON，包含草稿、调整和人工核查项")
    parser.add_argument("--evidence", type=Path, help="与原配置摘要一致的资产、成果和已确认字段")
    args = parser.parse_args()
    catalog = {(item["service_id"], item["version"]): item for item in load(ADAPTER_CATALOG)["fixtures"]}
    source_hash = hashlib.sha256(args.source.read_bytes()).hexdigest()
    evidence = load(args.evidence) if args.evidence else {}
    if evidence and evidence.get("sourceSha256") != source_hash:
        parser.error("迁移依据与工程配置摘要不一致")
    draft, changes, review = build_preview(load(args.source), load(args.assets), catalog, evidence)
    result = {"sourceSha256": source_hash, "projectId": evidence.get("projectId"),
              "changes": changes, "manualReview": review, "configuration": draft}
    args.output.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
