"""对账只报告，不移除未登记、历史或在途数据。"""
import hashlib
import json
from pathlib import Path
import runpy
import tempfile
import unittest

store = runpy.run_path(str(Path(__file__).resolve().parents[2] / 'deploy/production/reconcile-storage.py'))
check, digest = store["reconcile"], store["digest"]


class StorageTest(unittest.TestCase):
    def setUp(self):
        self.sources = ["asset", "bundle", "publishedHistory", "offline", "trash"]
        self.objects = [dict(key=s, sha256=digest(s), size=15) for s in self.sources]
        self.ledger = dict(references=5, unknown=0, byKind={s: 1 for s in self.sources},
                           s3=[[s, digest(s), 15, s] for s in self.sources],
                           pending=[], sessionObjects=[], offlinePending=[])
        self.inventory = dict(references=5, s3={s: digest(s) for s in self.sources})
        self.date = "20261201T000000Z"

    def test_active_owners_versions_and_history(self):
        self.ledger.update(pending=[["A+ ~*", "桥梁/a", "v 1"]], sessionObjects=["staged"],
                           offlinePending=[["B", digest("wait")]])
        extras = ["projects/A%2B%20%7E*/assets/%E6%A1%A5%E6%A2%81%2Fa/v%201/" + digest("file"),
                  "staged", "offline/" + digest("B") + "/" + digest("wait"), "previous", "previous-different"]
        objects = self.objects + [dict(key=k, size=3, sha256=digest(k)) for k in extras]
        retained = {"previous": {digest("previous")}, "previous-different": {digest("old")}}
        report = check(self.date, self.ledger, self.inventory, objects, (retained, []))
        self.assertEqual(report["s3Sources"], self.ledger["byKind"])
        self.assertEqual(report["extraCounts"], dict(upload=2, offlinePending=1, retained=1, historyMismatch=1))
        self.assertNotIn("projects/", json.dumps(report))

    def test_hold_recheck_and_no_actions(self):
        extra = dict(key="unregistered", sha256=digest("extra"), size=7)
        objects = self.objects + [extra]
        def verify(date, previous, missing=False):
            return check(date, self.ledger, self.inventory, objects, ({}, ["unreadable"] if missing else []), previous)
        first = verify(self.date, None)
        self.assertEqual(first["extraCounts"], {"held": 1})
        pending = verify("20261230T235959Z", first)
        review = verify("20261231T000000Z", pending)
        self.assertEqual(pending["extraCounts"], {"held": 1})
        self.assertEqual(review["extraCounts"], {"review": 1})
        self.assertEqual(verify("20270101T000000Z", review, True)["extraCounts"], {"unknownHistory": 1})
        extra["sha256"] = digest("changed")
        self.assertEqual(verify("20270101T000000Z", review)["extraCounts"], {"held": 1})
        self.assertEqual(len(objects), 6)

    def test_missing_corrupt_duplicate_inconsistent_and_shared(self):
        for i in range(len(self.objects)):
            with self.subTest(kind=self.sources[i]), self.assertRaises(ValueError):
                check(self.date, self.ledger, self.inventory, self.objects[:i]+self.objects[i+1:], ({}, []))
        for wrong in [self.objects + [self.objects[0]],
                      [{**self.objects[0], "size": 9}] + self.objects[1:],
                      [{**self.objects[0], "sha256": digest("damaged")}] + self.objects[1:]]:
            with self.assertRaises(ValueError):
                check(self.date, self.ledger, self.inventory, wrong, ({}, []))
        self.ledger["s3"].append(["asset",digest("asset"),15,"bundle"])
        self.ledger["references"] += 1
        self.inventory["references"] += 1
        self.ledger["byKind"]["bundle"] += 1
        self.assertEqual(check(self.date, self.ledger, self.inventory, self.objects, ({}, []))["referencedKeys"],5)
        self.ledger["s3"][-1][1] = digest("other")
        with self.assertRaises(ValueError):
            check(self.date, self.ledger, self.inventory, self.objects, ({}, []))

    def test_history_digest_and_reproducible_report(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            old = root / "20261118T000000Z"
            old.mkdir()
            snapshot = root / self.date
            (snapshot / 's3').mkdir(parents=True)
            raw = json.dumps({"s3":{"orphan":digest("o")}})
            prior = old / "database-inventory.json"
            prior.write_text(raw)
            (old/"SHA256SUMS").write_text(hashlib.sha256(raw.encode()).hexdigest()+"  database-inventory.json\n")
            (snapshot/'database-inventory.json').write_text(json.dumps(self.inventory))
            objects = self.objects + [dict(key="orphan", size=6, sha256=digest("o"))]
            manifest = snapshot/'s3/manifest.json'
            manifest.write_text(json.dumps(objects))
            ledger = root/"ledger"
            ledger.write_text(json.dumps(self.ledger))
            output = root/".storage-audit"/(self.date+".json")
            store["audit"](snapshot, ledger)
            first = output.read_bytes()
            store["audit"](snapshot, ledger)
            self.assertEqual(first, output.read_bytes())
            self.assertEqual(json.loads(first)["extraCounts"], {"retained": 1})
            prior.write_text(raw+" ")
            store["audit"](snapshot, ledger)
            self.assertEqual(json.loads(output.read_bytes())["extraCounts"], {"unknownHistory": 1})
            self.assertEqual(json.loads(manifest.read_text()), objects)
