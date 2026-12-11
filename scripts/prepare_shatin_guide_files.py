#!/usr/bin/env python3
"""从沙田配置包准备逐件登记文件和当前工程的配置。"""

import argparse
from hashlib import sha256
from io import BytesIO
import json
from pathlib import Path, PurePosixPath
import re
from zipfile import BadZipFile, ZipFile

ONLINE_IMAGE_ID = "GIS-AERIAL"
SETUP_ID = "PROJECT-SETUP"
OPTIONAL_SOURCE_IDS = {"GIS-NATIVE-IMAGE", "GIS-NATIVE-FOOTPRINTS", "GIS-DTM-ASC"}


def upload_entries(entries):
    separate = OPTIONAL_SOURCE_IDS | {ONLINE_IMAGE_ID, SETUP_ID}
    return [entry for entry in entries if entry["assetId"] not in separate]


def prepare_files(archive, project_id, destination):
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_-]{0,63}", project_id):
        raise ValueError("请输入工作台中已创建的工程编号。")

    prepared = {}
    with ZipFile(archive) as outer, ZipFile(BytesIO(outer.read("02-assets.zip"))) as inner:
        entries = json.loads(inner.read("assets.json"))["assets"]
        for entry in entries:
            asset_id = entry["assetId"]
            source = entry["path"]
            relative = PurePosixPath(source)
            if not relative.parts or relative.is_absolute() or ".." in relative.parts or "\\" in source or ":" in source:
                raise ValueError(f"资料包中的相对路径无效（{source}）。")
            payload = inner.read(source)
            if sha256(payload).hexdigest() != entry["sha256"]:
                raise ValueError(f"资料包中的文件摘要不匹配（{source}）。")
            if asset_id in OPTIONAL_SOURCE_IDS or asset_id == ONLINE_IMAGE_ID:
                continue
            if entry.get("bindProject") or asset_id == SETUP_ID:
                document = json.loads(payload)
                if entry.get("bindProject"):
                    if document.get("projectId") != "${projectId}":
                        raise ValueError(f"工程绑定模板无效（{source}）。")
                    document["projectId"] = project_id
                if asset_id == "GIS-GLOBE":
                    document["imagery"]["source"] = "https://dataspace.copernicus.eu/"
                    document["logoJpeg"] = ""
                if asset_id == SETUP_ID:
                    attribution = document["geography"]["attribution"]
                    attribution["labelZh"] = "香港地政总署 / NASA / USGS / 含经处理的 Copernicus Sentinel-2 数据"
                    attribution["labelEn"] = "Hong Kong Lands Department / NASA / USGS / Contains modified Copernicus Sentinel data"
                payload = json.dumps(document, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
            prepared[source] = payload

    uploads = [
        {"assetId": entry["assetId"], "path": entry["path"], "version": entry["version"],
         "mediaType": entry["mediaType"], "sha256": sha256(prepared[entry["path"]]).hexdigest(),
         "byteSize": len(prepared[entry["path"]])}
        for entry in upload_entries(entries)
    ]
    destination.mkdir()
    for source, payload in prepared.items():
        target = destination.joinpath(*PurePosixPath(source).parts)
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(payload)
    (destination / "upload-list.json").write_text(
        json.dumps(uploads, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    return uploads


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path, help="外层 is3-water-configuration.zip")
    parser.add_argument("project_id", help="工作台中已新建的工程编号")
    parser.add_argument("destination", type=Path, help="尚不存在的输出目录")
    args = parser.parse_args()
    try:
        uploads = prepare_files(args.archive, args.project_id, args.destination)
    except (BadZipFile, KeyError, OSError, ValueError) as failure:
        parser.exit(1, f"准备失败。{failure}\n")
    print(f"已准备 {len(uploads)} 个逐件登记文件和工程配置。")


if __name__ == "__main__":
    main()
