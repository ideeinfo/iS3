from ast import literal_eval
from hashlib import sha256
from html.parser import HTMLParser
from io import BytesIO
import json
import csv
from pathlib import Path
import re
import runpy
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
from zipfile import ZipFile


SCRIPTS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))
guide = runpy.run_path(str(SCRIPTS / "build-case-guides.py"))
provision = runpy.run_path(str(SCRIPTS / "provision-case-guide-downloads.py"))["provision"]
HELP = guide["HELP"]
SAMPLES = SCRIPTS.parent / "samples"


class References(HTMLParser):
    def __init__(self, html):
        super().__init__()
        self.downloads = {}
        self.images = set()
        self.feed(html)

    def handle_starttag(self, tag, attrs):
        a = dict(attrs)
        if tag == "img":
            self.images.add(a["src"])
        if tag == "a" and "data-download-asset" in a:
            self.downloads[a["data-download-asset"]] = a


class CaseGuideDelivery(unittest.TestCase):
    def test_help_navigation_matches_workbench_sidebar(self):
        source = (HELP.parents[1] / "src/router/routes.ts").read_text(encoding="utf-8")
        domains = dict(re.findall(r"\{ id: '([^']+)'[^{}\n]+ navZh: '([^']+)'", source))
        rows = re.findall(r"^\s*(\['P\d+'[^\n]+\]),$", source, re.MULTILINE)
        routes = {page: (domains[domain], label)
                  for page, domain, _, _, _, _, label, _ in map(literal_eval, rows)}
        spec = json.loads((SCRIPTS.parent / "ui-routes-spec.json").read_text(encoding="utf-8"))
        self.assertEqual(set(routes), {page["pageId"] for page in spec["pages"]})

        # The DAG guide also uses arrows for dependencies between resource types.
        dependencies = {"原件 → 模型", "模型 → 孪生组"}
        paths = [f"{group} → {label}" for group, label in routes.values()]
        for path in sorted(HELP.glob("*.html")):
            html = path.read_text(encoding="utf-8")
            labels = set(re.findall(r"「([^「」<>]*→[^「」<>]*)」", html))
            for label in sorted(labels - dependencies):
                with self.subTest(page=path.name, navigation=label):
                    self.assertTrue(label in paths, f"工作台侧栏没有路径 {label}")

        operations = (HELP / "功能与列表操作.html").read_text(encoding="utf-8")
        for page, label in re.findall(r"<tr><td>(P\d+) ([^<]+)</td>", operations):
            with self.subTest(overview=page):
                self.assertEqual(label, routes[page][1])
        group_ids = {label: key for key, label in domains.items()}
        expected = {key: [] for key in domains}
        for page, (group, label) in routes.items():
            expected[group_ids[group]].append(("matrix-" + page.lower(), label))
        toc = operations.split('class="toc operation-toc"', 1)[1].split("</nav>", 1)[0]
        matrix = operations.split('id="matrix"', 1)[1].split('id="workspace-roles"', 1)[0]
        nav_groups = re.findall(
            r'<details data-operation-group="foundation-([^"]+)"[^>]*>\s*<summary>([^<]+)</summary>(.*?)</details>',
            toc, re.DOTALL,
        )
        table_groups = re.findall(
            r'<section class="operation-group" id="foundation-([^"]+)"[^>]*>\s*<h3[^>]+>([^<]+)</h3>(.*?)</section>',
            matrix, re.DOTALL,
        )
        for groups, pattern in ((nav_groups, r'<a href="#([^"]+)">([^<]+)</a>'),
                                (table_groups, r'<tr id="([^"]+)"><th scope="row">([^<]+)</th>')):
            self.assertEqual([(key, label) for key, label, _ in groups], list(domains.items()))
            for key, _, markup in groups:
                self.assertEqual(re.findall(pattern, markup), expected[key])
        self.assertNotRegex(toc, r"\bR[1-5]\b")

    def test_role_guide_uses_every_workbench_role_name(self):
        contract = json.loads((SCRIPTS.parent / "platform.openapi.json").read_text(encoding="utf-8"))
        roles = contract["components"]["schemas"]["AuthSession"]["properties"]["role"]["enum"]
        locale = (HELP.parents[1] / "src/locales/zh-CN.ts").read_text(encoding="utf-8")
        labels = dict(re.findall(r"^\s+([a-z_]+): '([^']+)',", locale, re.MULTILINE))
        operations = (HELP / "功能与列表操作.html").read_text(encoding="utf-8")
        roles_section = operations.split('id="workspace-roles"', 1)[1].split("</section>", 1)[0]
        self.assertCountEqual(re.findall(r'<th scope="row">([^<]+)</th>', roles_section),
                              [labels[role] for role in roles])

    def test_provision_reuses_matching_files_and_rejects_conflicts_before_database_writes(self):
        payload = b"example zip"
        digest = sha256(payload).hexdigest()
        item = dict(assetId="CASE-GUIDE-EXAMPLE", projectId="DEMO", version="1", sha256=digest, byteSize=len(payload),
                    mediaType="application/zip", filename="is3-example-configuration.zip", file=f"case-guides/is3-example-{digest[:12]}.zip")
        with TemporaryDirectory() as tmp, patch("subprocess.run") as psql:
            root = Path(tmp)
            (root / item["filename"]).write_bytes(payload)
            (root / "downloads.json").write_text(json.dumps({"example": item}))
            provision(root, root / "samples", "test-db")
            provision(root, root / "samples", "test-db")
            stored = root / "samples" / "files" / item["file"]
            self.assertEqual(stored.read_bytes(), payload)
            stored.write_bytes(b"changed")
            with self.assertRaises(ValueError):
                provision(root, root / "samples", "test-db")
            self.assertEqual(psql.call_count, 2)
            self.assertEqual(stored.read_bytes(), b"changed")

    def test_pages_match_current_catalog_and_generate_native_offline_downloads(self):
        catalog = json.loads((SAMPLES / "project-assets.json").read_text())
        home = (HELP / "index.html").read_text()
        cards = References(home).downloads
        with TemporaryDirectory() as tmp:
            packages = Path(tmp)
            inventory = {}
            for key, (filename, *_) in guide["CASES"].items():
                if key == "water":
                    catalog_row = next(item for item in reversed(catalog["PRJ-SHATIN"]["scopedAssets"])
                                       if item["assetId"] == "CASE-GUIDE-WATER")
                    item = dict(catalog_row, projectId="PRJ-SHATIN", filename="is3-water-configuration.zip")
                    inventory[key] = item
                    (packages / item["filename"]).symlink_to(SAMPLES / "files" / item["file"])
                    self.assertEqual((HELP / filename).read_text(), guide["case_page"](key, packages, item))
                    offline = guide["case_page"](key, packages, item, offline=True)
                    self.assertFalse(References(offline).downloads)
                    self.assertIn('href="packages/is3-water-inputs-configuration.zip"', offline)
                    continue
                asset_id = f"CASE-GUIDE-{key.upper()}"
                card = cards[asset_id]
                project = card["data-project"]
                latest = [row for row in catalog[project]["scopedAssets"] if row["assetId"] == asset_id][-1]
                source = SAMPLES / "files" / latest["file"]
                self.assertEqual((card["data-download-version"], card["data-sha256"], int(card["data-bytes"])),
                                 (latest["version"], sha256(source.read_bytes()).hexdigest(), source.stat().st_size))
                (packages / card["download"]).symlink_to(source)
                item = dict(latest, projectId=project, filename=card["download"])
                inventory[key] = item
                self.assertEqual((HELP / filename).read_text(), guide["case_page"](key, packages, item))
                offline = guide["case_page"](key, packages, item, offline=True)
                self.assertFalse(References(offline).downloads)
                self.assertIn(f'href="packages/{card["download"]}"', offline)
                for text in ("预检配置", "发布配置", "配置已生效", "初始成员仅有创建者"):
                    self.assertIn(text, offline)
                product_help = offline.split('id="step-06"', 1)[1].split("</section>", 1)[0]
                sampling_help = offline.split('id="step-07"', 1)[1].split("</section>", 1)[0]
                with ZipFile(source) as archive:
                    product = json.loads(archive.read("06-product.json"))
                    rule = json.loads(archive.read("06-template.json"))
                    self.assertNotIn("template", product)
                    self.assertEqual(product["templateRef"], {key: rule[key] for key in ("templateId", "version")})
                    sample_files = {name for name in archive.namelist()
                                    if name.startswith("telemetry/") and name.endswith(".ndjson")}
                template_id = guide["code"](rule["templateId"])
                self.assertIn(guide["code"](rule["templateId"] + " · v" + rule["version"]), product_help)
                self.assertIn(template_id, sampling_help)
                self.assertIn('href="#step-06"', sampling_help)
                self.assertTrue(sample_files)
                self.assertEqual(set(re.findall(r"<td><code>(telemetry/[^<]+)</code></td>", sampling_help)),
                                 sample_files)
                for caption in ("选择 NDJSON / CSV 报文文件", "使用工程配置", "1. 执行试采预览", "2. 激活通道绑定"):
                    self.assertIn(caption, sampling_help)
            self.assertEqual(home, guide["index"](inventory, packages))
            offline_home = guide["index"](inventory, packages, offline=True)
            self.assertIn('href="功能与列表操作.html#workspace-roles"', offline_home)
            self.assertIn('href="packages/is3-pump-configuration.zip"', offline_home)
            self.assertNotIn("登记完毕后系统预检并发布", offline_home)

    def test_shatin_workbench_download_carries_only_tabular_and_native_inputs(self):
        html = (HELP / "01-香港沙田防洪.html").read_text(encoding="utf-8")
        for phrase in ("导入 CSV / Excel", "批量选择 ASC", "发布工程配置", "开始计算", "接收成果",
                       "0.140 m", "0.310 m", "0.120 m", "第 284 行第 381 列", "用户选择及提交的 JSON 文件均为 0",
                       "COPERNICUS-DEM", "SENTINEL2-RGB", "31.79 m³", "19.65 m³", "GUIDE-WATER-TWINS",
                       "PT-01历史补录.csv", "PT-02历史补录.csv", "历史 CSV 补录", "确认补录", "原始观测",
                       "只读巡检员", "可以保留当前的「工程与数据管理员」岗位"):
            self.assertIn(phrase, html)
        for obsolete_action in ("导入字典 JSON", "导入工程配置 JSON", "02-assets.zip", "27 个", "批量回放（内网）"):
            self.assertNotIn(obsolete_action, html)
        item = guide["shatin_input_item"]()
        card = References(html).downloads[item["assetId"]]
        archive = SAMPLES / "files" / item["file"]
        self.assertEqual((int(card["data-bytes"]), card["data-sha256"], card["data-download-version"]),
                         (archive.stat().st_size, sha256(archive.read_bytes()).hexdigest(), item["version"]))
        catalog = json.loads((SAMPLES / "project-assets.json").read_text(encoding="utf-8"))
        original = next(item for item in reversed(catalog["PRJ-SHATIN"]["scopedAssets"])
                        if item["assetId"] == "CASE-GUIDE-WATER")
        with ZipFile(archive) as inputs, ZipFile(SAMPLES / "files" / original["file"]) as baseline, \
                ZipFile(BytesIO(baseline.read("02-assets.zip"))) as native:
            self.assertIsNone(inputs.testzip())
            self.assertEqual(set(inputs.namelist()), {
                "沙田工程台账.csv", "北入口.glb", "水深时次.csv", "depth-0815.asc", "depth-0830.asc",
                "沙田测绘DTM-5m.tif", "沙田正射.webp", "沙田周边建筑.glb", "NS23-隧道.glb", "NS23分区复演.csv",
                "北入口水尺报文.csv", "备用水尺报文.csv", "资料来源及许可.md",
                "PT-01历史补录.csv", "PT-02历史补录.csv",
            })
            self.assertEqual(inputs.read("北入口.glb")[:4], b"glTF")
            table = inputs.read("水深时次.csv").decode("utf-8-sig").splitlines()
            self.assertEqual(table, ["simulation_time,file_name", "2026-11-16T08:15:00+08:00,depth-0815.asc",
                                     "2026-11-16T08:30:00+08:00,depth-0830.asc"])
            for filename, reference in {
                "沙田测绘DTM-5m.tif": "elevation-source.tif", "沙田正射.webp": "aerial-wgs84.webp",
                "沙田周边建筑.glb": "reference-buildings.glb", "NS23-隧道.glb": "ns23/ns23.glb",
            }.items():
                self.assertEqual(inputs.read(filename), native.read(reference))
            frames = list(csv.DictReader(inputs.read("NS23分区复演.csv").decode("utf-8-sig").splitlines()))
            self.assertEqual(len(frames), 30)
            self.assertEqual(len({frame["time"] for frame in frames}), 10)
            peak = [row for row in frames if row["time"] == "2026-11-16T08:50:00+08:00"]
            self.assertEqual(next(row["depth_m"] for row in peak if row["zone_id"] == "NW"), "0.3762")
            self.assertAlmostEqual(sum(float(row["volume_m3"]) for row in peak), 31.7894)
            for filename, values in (("北入口水尺报文.csv", ["120", ""]), ("备用水尺报文.csv", ["100", "130"])):
                frames = list(csv.DictReader(inputs.read(filename).decode("utf-8-sig").splitlines()))
                self.assertEqual([frame["value"] for frame in frames], values)
            accepted_history = (
                ("PT-01历史补录.csv", "GAUGE-A", [120, None],
                 "da7a77b2d507cfa7c07e63e6bf33520dcf2e59deab35b26b3cc584c3efb3f028"),
                ("PT-02历史补录.csv", "GAUGE-B", [100, 130],
                 "e3958f2115c22c3e9a7a2a8f907f4c2ad11f2b068fe1a59d2d551dffe005b72b"),
            )
            for filename, device, values, digest in accepted_history:
                history = inputs.read(filename)
                self.assertEqual(sha256(history).hexdigest(), digest)
                reader = csv.DictReader(history.decode("utf-8").splitlines())
                self.assertEqual(reader.fieldnames, ["sampledAt", "deviceId", "channel", "seq", "payload"])
                self.assertEqual([(row["deviceId"], row["channel"], json.loads(row["payload"])["depth_mm"])
                                  for row in reader], [(device, "h", value) for value in values])
            for filename in ("depth-0815.asc", "depth-0830.asc"):
                self.assertEqual(inputs.read(filename), baseline.read("gis/" + filename))

    def test_all_published_illustrations_are_readable_by_web_server(self):
        for page in HELP.glob("*.html"):
            for name in References(page.read_text()).images:
                path = HELP / name
                with self.subTest(page=page.name, image=name):
                    self.assertTrue(path.is_file())
                    self.assertTrue(path.stat().st_mode & 0o004)

    def test_campus_notes_describe_each_delivered_extent(self):
        card = References((HELP / "index.html").read_text()).downloads["CASE-GUIDE-ENERGY"]
        project = json.loads((SAMPLES / "project-assets.json").read_text())[card["data-project"]]
        item = next(i for i in project["scopedAssets"] if i["assetId"] == "CASE-GUIDE-ENERGY" and i["version"] == card["data-download-version"])
        with ZipFile(SAMPLES / "files" / item["file"]) as outer, ZipFile(BytesIO(outer.read("02-assets.zip"))) as inner:
            notes = outer.read("资料来源及许可.md").decode()
            rasters = json.loads(inner.read("gis-source/raster-sources.json"))
            outlines = json.loads(inner.read("gis-source/siping-osm-buildings.geojson"))
            for bbox in (rasters["boundsWgs84"], outlines["bbox"]):
                self.assertIn(str(bbox), notes)
            for raster in rasters["rasters"]:
                self.assertIn(f"{raster['width']} 列 × {raster['height']} 行", notes)
                self.assertIn(raster["source"], notes)
