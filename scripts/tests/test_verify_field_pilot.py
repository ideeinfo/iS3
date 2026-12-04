import hashlib
import json
import runpy
import tempfile
import unittest
from pathlib import Path


check = runpy.run_path(str(Path(__file__).resolve().parents[1] / "verify-field-pilot.py"))["check"]


class FieldPilotTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        times = ["2026-01-01T00:00:00Z", "2026-01-01T00:02:00Z", "2026-01-01T00:04:00Z"]
        self.spec = dict(projectId="field-test", pointId="pt", deviceId="device", channel="input",
                         rawField="mm", rawUnit="mm", unit="m", factor=".001", measurementTolerance="0",
                         disconnectedAt="2026-01-01T00:01:00Z", reconnectedAt="2026-01-01T00:03:00Z", files={})
        frames = [dict(deviceId="device", channel="input", seq=i, sampledAt=t, payload={"mm": 5})
                  for i, t in enumerate(times)]
        self.save("deviceFrames", b"\n".join(json.dumps(r).encode() for r in [*frames, frames[1]]))
        self.observations = dict(projectId="field-test", pointId="pt", items=[
            dict(sampledAt=t, pointId="pt", rawUnit="mm", unit="m", rawValue=5, value=.005,
                 receivedAt=times[2] if i == 1 else t) for i, t in enumerate(times)])
        observation_hash = self.save("observations", self.observations)
        common = dict(caseId="case", inputSha256=self.save("solverInput", b"test input"), unit="m", values={"mesh": 3})
        self.save("reference", {**common, "absoluteTolerance": .01})
        self.result = dict(**common, projectId="field-test", observationSha256=observation_hash, resultId="run",
                           modelVersion="v1", crs="local", solverVersion="fixture.v1")
        self.save("solver", self.result)
        self.scene = dict(projectId="field-test", pointId="pt", objectId="mesh", resultId="run", unit="m",
                          displayValue=3, modelVersion="v1", crs="local")
        self.save("scene", self.scene)
        self.save("sceneCapture", b"test scene")
        publication = dict(publicationId="pub", objectId="mesh", version="1", target="terminal")
        self.receipt = dict(receiptId="ack", stage="displayed", evidenceRef={"assetId": "proof", "version": "1"},
                            occurredAt=times[2])
        self.save("publication", dict(projectId="field-test", resultId="run", publication=publication,
                                      receipts=[self.receipt]))
        self.terminal = dict(**publication, receipt=self.receipt, proofSha256=self.save("terminalProof", b"proof"))
        self.save("terminal", self.terminal)

    def save(self, key, data):
        raw = data if isinstance(data, bytes) else json.dumps(data).encode()
        (self.root / key).write_bytes(raw)
        digest = hashlib.sha256(raw).hexdigest()
        self.spec["files"][key] = {"path": key, "sha256": digest}
        return digest

    def verify(self):
        manifest = self.root / "manifest.json"
        manifest.write_text(json.dumps(self.spec))
        return check(manifest)

    def test_matches_all_stages_and_deduplicates_device_retransmission(self):
        result = self.verify()
        self.assertEqual((result["frames"], result["replayed"], result["maxError"], result["receiptId"]),
                         (3, 1, "0", "ack"))

    def test_rejects_inconsistent_stage(self):
        early = [{**row, "receivedAt": row["sampledAt"]} for row in self.observations["items"]]
        for key, changed, message in [
            ("observations", {**self.observations, "items": early}, "恢复后补传"),
            ("observations", {**self.observations, "items": early[:1]}, "时间、数量或值"),
            ("solver", {**self.result, "values": {"mesh": 4}}, "与专业基准不符"),
            ("solver", {**self.result, "observationSha256": "unknown"}, "观测来源"),
            ("scene", {**self.scene, "modelVersion": "other"}, "模型版本或坐标系"),
            ("scene", {**self.scene, "crs": "other"}, "模型版本或坐标系"),
            ("terminal", {**self.terminal, "target": "other"}, "终端或发布对象"),
            ("terminal", {**self.terminal, "receipt": {**self.receipt, "evidenceRef": {"assetId": "proof"}}}, "带版本证据"),
        ]:
            with self.subTest(stage=key, reason=message):
                old = (self.root / key).read_bytes()
                self.save(key, changed)
                with self.assertRaisesRegex(ValueError, message):
                    self.verify()
                self.save(key, old)

    def test_rejects_replaced_proof_file(self):
        (self.root / "terminalProof").write_bytes(b"replaced")
        with self.assertRaisesRegex(ValueError, "证据摘要不符"):
            self.verify()
