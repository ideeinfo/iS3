from ast import literal_eval
from hashlib import sha256
from html.parser import HTMLParser
from io import BytesIO
import json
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
from prepare_shatin_guide_files import prepare_files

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
                result_text = "配置与资产引用通过预检" if key == "water" else "配置已生效"
                for text in ("预检配置", "发布配置", result_text, "初始成员仅有创建者"):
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

    def test_shatin_mixed_guide_matches_prepared_files_and_preserves_analytic_data(self):
        html = (HELP / "01-香港沙田防洪.html").read_text(encoding="utf-8")
        step = html.split('id="step-02"', 1)[1].split("</section>", 1)[0]
        self.assertNotIn("导入示例数据包 (ZIP)", html)
        for label in ("检索候选数据", "导入工程配置 JSON", "洪水核值场景", "发布修订"):
            self.assertIn(label, step)
        card = References(html).downloads["CASE-GUIDE-WATER"]
        catalog = json.loads((SAMPLES / "project-assets.json").read_text(encoding="utf-8"))
        assets = catalog[card["data-project"]]["scopedAssets"]
        package = SAMPLES / "files" / next(
            item["file"] for item in assets
            if item["assetId"] == "CASE-GUIDE-WATER" and item["version"] == card["data-download-version"]
        )
        project_id = "CASE-WATER-TEST"
        with TemporaryDirectory() as tmp, ZipFile(package) as outer:
            destination = Path(tmp) / "shatin-files"
            entries = prepare_files(package, project_id, destination)
            with ZipFile(BytesIO(outer.read("02-assets.zip"))) as inner:
                manifest = {entry["assetId"]: entry for entry in json.loads(inner.read("assets.json"))["assets"]}
                setup = json.loads(inner.read("project-setup.json"))
                original_globe = json.loads(inner.read("globe.json"))
            documented = re.findall(
                r"<td><code>([^<]+)</code></td><td><code>([^<]+)</code></td>"
                r"<td><code>([^<]+)</code></td><td><code>([^<]+)</code></td>", step
            )
            self.assertEqual(len(entries), 27)
            self.assertEqual(documented, [tuple(entry[k] for k in ("path", "assetId", "version", "mediaType"))
                                          for entry in entries])
            self.assertEqual(set(manifest) - {entry["assetId"] for entry in entries},
                             {"PROJECT-SETUP", "GIS-AERIAL", "GIS-NATIVE-IMAGE", "GIS-NATIVE-FOOTPRINTS", "GIS-DTM-ASC"})
            for entry in entries:
                payload = (destination / entry["path"]).read_bytes()
                self.assertEqual(sha256(payload).hexdigest(), entry["sha256"])
                self.assertEqual(len(payload), entry["byteSize"])
                if manifest[entry["assetId"]].get("bindProject"):
                    self.assertEqual(json.loads(payload)["projectId"], project_id)
                else:
                    self.assertEqual(entry["sha256"], manifest[entry["assetId"]]["sha256"])
            globe = json.loads((destination / "globe.json").read_bytes())
            self.assertEqual(globe["bounds"], original_globe["bounds"])
            for coordinate in globe["bounds"]:
                self.assertIn(guide["code"](coordinate), step)
            self.assertEqual(globe["imagery"]["assetId"], "GIS-AERIAL")
            self.assertEqual(globe["imagery"]["source"], "https://dataspace.copernicus.eu/")
            self.assertEqual(globe["verticalDatum"], "HKPD")
            rebuilt = json.loads((destination / "project-setup.json").read_bytes())
            self.assertEqual(rebuilt["flood"], setup["flood"])
            self.assertEqual(rebuilt["geography"]["image"], {"assetId": "GIS-MAP", "version": "1"})
            self.assertIn("Copernicus", rebuilt["geography"]["attribution"]["labelZh"])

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
