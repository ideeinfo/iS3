import hashlib
import io
import json
from pathlib import Path
import runpy
import tarfile
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest
from unittest.mock import Mock


ROOT = Path(__file__).resolve().parents[2]
check = runpy.run_path(str(ROOT / "scripts/check-junit-reports.py"))["check"]
verify = runpy.run_path(str(ROOT / "deploy/production/verify-backup-files.py"))["verify"]
probe = runpy.run_path(str(ROOT / "deploy/production/ci-s3-ready.py"))["probe"]


class StorageReadinessTest(unittest.TestCase):
    class ServiceError(Exception):
        def __init__(self, status):
            self.response = {"ResponseMetadata": {"HTTPStatusCode": status}}

    def setUp(self):
        self.client = Mock()
        self.client.exceptions = SimpleNamespace(ClientError=self.ServiceError)
        self.wait = Mock()
        self.client.get_object.side_effect = lambda **kw: {
            "Body": io.BytesIO(self.client.put_object.call_args.kwargs["Body"])}

    def test_transient_storage_failure_requires_successful_readback_and_cleanup(self):
        self.client.put_object.side_effect = [self.ServiceError(500), None]
        probe(self.client, self.wait)
        self.wait.assert_called_once_with(1)
        self.assertEqual(self.client.put_object.call_count, 2)
        self.assertEqual(self.client.get_object.call_count, 1)
        self.client.delete_object.assert_called_once_with(**self.client.get_object.call_args.kwargs)
        self.client.delete_bucket.assert_called_once_with(**self.client.create_bucket.call_args.kwargs)

    def test_persistent_failure_fails_closed(self):
        self.client.put_object.side_effect = self.ServiceError(503)
        with self.assertRaises(self.ServiceError):
            probe(self.client, self.wait)
        self.assertEqual(self.client.put_object.call_count, 5)
        self.assertEqual(self.wait.call_count, 4)
        self.client.delete_bucket.assert_called_once()

    def test_mismatch_or_permission_failure_is_not_retried(self):
        self.client.get_object.side_effect = lambda **kw: {"Body": io.BytesIO(b"wrong")}
        with self.assertRaises(ValueError):
            probe(self.client, self.wait)
        self.client.put_object.side_effect = self.ServiceError(403)
        with self.assertRaises(self.ServiceError):
            probe(self.client, self.wait)
        self.wait.assert_not_called()
        self.assertEqual(self.client.delete_bucket.call_count, 2)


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
