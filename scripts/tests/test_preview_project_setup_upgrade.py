import json
from pathlib import Path
import runpy
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest


SCRIPT = Path(__file__).resolve().parents[1] / "preview-project-setup-upgrade.py"
build_preview = runpy.run_path(str(SCRIPT))["build_preview"]


def ref(asset, version):
    return {"assetId": asset, "version": version}


def old_profile():
    return {
        "schemaVersion": 1,
        "profile": {
            "modelLayers": [{"assetId": "MODEL-26"}],
            "registration": {"primaryAssetId": "MODEL-26"},
            "homePreview": {"timeSeriesAssetId": "CRANK"},
        },
        "runs": [],
    }


class MigrationTest(unittest.TestCase):
    def test_resolves_authored_and_unique_versions(self):
        source = old_profile()
        source["referencedAssets"] = [ref("CRANK", "7")]
        catalog = [ref("MODEL-26", "3"), ref("CRANK", "1"), ref("CRANK", "7")]
        draft, changes, review = build_preview(source, catalog, {})

        self.assertEqual(review, [])
        self.assertEqual(draft["profile"]["modelLayers"][0]["version"], "3")
        self.assertEqual(draft["profile"]["registration"]["primaryVersion"], "3")
        self.assertEqual(draft["profile"]["homePreview"]["timeSeriesAsset"], ref("CRANK", "7"))
        self.assertNotIn("timeSeriesAssetId", draft["profile"]["homePreview"])
        self.assertEqual(source["profile"]["homePreview"]["timeSeriesAssetId"], "CRANK")
        self.assertTrue(all(change["basis"] for change in changes))

    def test_reports_ambiguous_and_missing_versions(self):
        source = old_profile()
        source["referencedAssets"] = [ref("CRANK", "9")]
        draft, _, review = build_preview(source, [ref("MODEL-26", "1"), ref("MODEL-26", "3"), ref("CRANK", "7")], {})

        by_field = {entry["field"]: entry for entry in review}
        self.assertEqual(by_field["profile.modelLayers[0].version"]["registered"], ["1", "3"])
        self.assertEqual(by_field["profile.homePreview.timeSeriesAsset"]["declared"], ["9"])
        self.assertNotIn("version", draft["profile"]["modelLayers"][0])
        self.assertNotIn("timeSeriesAsset", draft["profile"]["homePreview"])

    def test_uses_original_bindings_and_observed_policy(self):
        source = old_profile()
        source["flood"] = {"times": ["2026-12-01T08:55:00+09:00"]}
        source["iot"] = {"productId": "PRESSURE"}
        source["profile"]["surveyedFacility"] = {
            "id": "FAC-A", "anchor": {"longitude": 114.2, "latitude": 22.4, "heightM": 3.214, "verticalDatum": "LOCAL-A"},
        }
        assets = [ref("MODEL-26", "3"), ref("CRANK", "7")]
        assets.extend(ref(name, "9") for name in ("GIS-MAP", "GIS-SCENE"))
        policy = {"thresholdM": 0.48, "timeZone": "Asia/Tokyo", "leadMinutes": [], "initialIndex": 0}
        evidence = {"bindings": [{"gatewayId": "STATION-X"}],
                    "observed": {"flood.replay": {"value": policy, "source": "回放实测"}}}
        draft, changes, review = build_preview(source, assets, {}, evidence)

        self.assertEqual(draft["iot"]["gatewayId"], "STATION-X")
        self.assertEqual(draft["flood"]["replay"], policy)
        self.assertEqual(draft["geography"]["scene"], ref("GIS-SCENE", "9"))
        self.assertEqual(draft["profile"]["surveyedFacility"]["anchor"],
                         source["profile"]["surveyedFacility"]["anchor"])
        self.assertEqual({entry["field"] for entry in review}, {"geography.overview", "geography.region"})
        self.assertTrue(all(change["basis"] for change in changes))

    def test_requires_explicit_anchor_on_declared_facilities_in_every_schema(self):
        for version in (1, 2):
            source = old_profile()
            source["schemaVersion"] = version
            source["profile"]["surveyedFacility"] = {"id": "FAC-A", "longitude": 7, "latitude": 46, "heightHKPD": 310}
            with self.subTest(version=version), self.assertRaisesRegex(ValueError, "surveyedFacility.anchor"):
                build_preview(source, [], {})

    def test_does_not_supply_unobserved_gateway_or_replay(self):
        source = old_profile()
        source["iot"] = {"productId": "PRESSURE"}
        source["flood"] = {"times": []}
        draft, _, review = build_preview(source, [], {})
        self.assertNotIn("gatewayId", draft["iot"])
        self.assertNotIn("replay", draft["flood"])
        self.assertTrue({"iot.gatewayId", "flood.replay"} <= {entry["field"] for entry in review})

    def test_rejects_evidence_for_different_source_digest(self):
        with TemporaryDirectory() as temp:
            folder = Path(temp)
            source, assets, evidence, result = (folder / name for name in (
                "source.json", "assets.json", "evidence.json", "result.json",
            ))
            source.write_text(json.dumps(old_profile()))
            assets.write_text("[]")
            evidence.write_text(json.dumps({"sourceSha256": "0" * 64, "observed": {}}))
            command = [sys.executable, str(SCRIPT), str(source), str(assets), str(result), "--evidence", str(evidence)]
            done = subprocess.run(command, capture_output=True, text=True, check=False)
            self.assertNotEqual(done.returncode, 0)
            self.assertIn("迁移依据与工程配置摘要不一致", done.stderr)
            self.assertFalse(result.exists())


if __name__ == "__main__":
    unittest.main()

