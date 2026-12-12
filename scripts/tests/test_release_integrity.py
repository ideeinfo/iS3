import hashlib
import io
import json
from pathlib import Path
import runpy
import tarfile
from tempfile import TemporaryDirectory
import unittest


ROOT = Path(__file__).resolve().parents[2]
check = runpy.run_path(str(ROOT / "scripts/check-junit-reports.py"))["check"]
verify = runpy.run_path(str(ROOT / "deploy/production/verify-backup-files.py"))["verify"]


class ReleaseIntegrityTest(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)

    def test_missing_empty_or_skipped_suite_blocks_release(self):
        src = self.root / "src/test/java"
        src.mkdir(parents=True)
        (src / "QueueTest.java").touch()
        report = self.root / "target/surefire-reports/TEST-QueueTest.xml"
        report.parent.mkdir(parents=True)
        with self.assertRaises(ValueError):
            check(self.root)
        for body in ['<testsuite name="QueueTest" tests="0"/>',
                     '<testsuite name="QueueTest" tests="1"><testcase><skipped/></testcase></testsuite>']:
            report.write_text(body)
            with self.assertRaises(ValueError):
                check(self.root)
        report.write_text('<testsuite name="QueueTest" tests="1"><testcase/></testsuite>')
        check(self.root)

    def test_package_member_and_offline_reference_must_be_readable(self):
        folder = self.root / "s3"
        folder.mkdir()
        data = b"original"
        digest = hashlib.sha256(data).hexdigest()
        item = dict(key="child", filename="0000000000.object", size=len(data), sha256=digest)
        (folder / "manifest.json").write_text(json.dumps([item]))
        (folder / item["filename"]).write_bytes(data)
        with tarfile.open(self.root / "legacy-uploads.tar", "w") as archive:
            entry = tarfile.TarInfo("./original")
            entry.size = len(data)
            archive.addfile(entry, io.BytesIO(data))
        inventory = dict(s3={"child": digest}, uploads={"original": digest})
        verify(self.root, inventory)
        for scheme in ("uploads", "s3"):
            with self.assertRaises(ValueError):
                verify(self.root, {**inventory, scheme: {"missing-child": digest}})
        (folder / item["filename"]).write_bytes(b"modified")
        with self.assertRaises(ValueError):
            verify(self.root, inventory)
