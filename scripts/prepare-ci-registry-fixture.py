"""仅供无官方资料挂载的托管 CI 使用。构造最小表格和二进制范围读取样本。"""
from hashlib import sha256
import json
from pathlib import Path
import sys

from openpyxl import Workbook

root = Path(sys.argv[1])
root.mkdir(mode=0o700)
bridge = root / "01_桥梁监测官方案例"
campus = root / "02_建筑能耗官方案例"
bridge.mkdir()
campus.mkdir()


def table(file, fields, data):
    book = Workbook()
    sheet = book.active
    sheet.append([None, *fields])
    for _ in range(4):
        sheet.append([None])
    for row in data:
        sheet.append([None, *row])
    book.save(file)


table(bridge / "裂缝监测点数据表.xlsx", ["monCode", "monName", "monType", "deviceCode"],
      [(f"C{i:02}", f"测点{i}", "裂缝", f"C_censor{i:02}") for i in range(1, 5)])
table(campus / "建筑数据.xlsx", ["building_id", "building_name", "building_year", "building_area"],
      [(f"SPL_{i:03}", f"楼栋{i}", 2001, 46240) for i in (88, 92, 93, 94)])
table(campus / "建筑年度电量数据.xlsx", ["building_id", "year", "year_electricity"],
      [("SPL_088", 2023, 3699200)])
for file in (bridge / "桥梁.fbx", bridge / "裂缝监测点.FBX", campus / "四平路建筑.FBX"):
    file.write_bytes(b"Kaydara FBX Binary\x00\x1a\x00" + file.name.encode())
files = [dict(relativePath=str(f.relative_to(root)), byteSize=f.stat().st_size,
              sha256=sha256(f.read_bytes()).hexdigest()) for f in root.glob("*/*")]
(root / "DATASET_MANIFEST.json").write_text(json.dumps(dict(files=files)), encoding="utf-8")
print("托管 CI 使用合成契约样本，原始官方资料另在完整工作区验收")
