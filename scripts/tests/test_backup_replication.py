"""异机副本在损坏、重复或缺失时不得替换已验收数据。"""
from pathlib import Path
import runpy
import tempfile
import unittest
import os
import io
import tarfile

MODULE = Path(__file__).resolve().parents[2] / "deploy/production/replicate-backup.py"
try:
    backup = runpy.run_path(str(MODULE))
except ModuleNotFoundError as exc:
    if exc.name != "cryptography":
        raise
    backup = None


@unittest.skipIf(backup is None, "异机接收端需要 cryptography")
class BackupReplicationTest(unittest.TestCase):
    def test_authenticated_copy_and_immutable_target(self):
        from cryptography.exceptions import InvalidTag
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            payload, target, restored = root / "source", root / "snapshot.gcm", root / "restored"
            key = os.urandom(32)
            payload.write_bytes(os.urandom(1_048_617))
            backup["publish"](payload, target, key, root)
            backup["crypt"](target, restored, key, target.name, True)
            self.assertEqual(payload.read_bytes(), restored.read_bytes())
            with self.assertRaises(FileExistsError):
                backup["publish"](payload, target, key, root)
            with self.assertRaises(InvalidTag):
                backup["crypt"](target, root / "wrong", key, "another.gcm", True)
            bad = bytearray(target.read_bytes())
            bad[len(bad) // 2] ^= 1
            target.write_bytes(bad)
            with self.assertRaises(InvalidTag):
                backup["crypt"](target, root / "invalid", key, target.name, True)

    def test_rejects_invalid_or_duplicate_files(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            root = root / "new"
            root.mkdir()
            for i, names in enumerate([["../outside"], ["database.dump", "database.dump"]]):
                with self.subTest(names=names):
                    package = root / f"invalid-{i}.tar"
                    with tarfile.open(package, "w") as tar:
                        for name in names:
                            tar.addfile(tarfile.TarInfo(name), io.BytesIO())
                    with self.assertRaises((ValueError, FileExistsError)):
                        backup["unpack"](package, root)
                    self.assertFalse((root.parent / "outside").exists())

    def test_rotation_protects_manual_replacements_and_last_remote_copy(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            stamps = [f"20261212T0{i}0000Z" for i in range(6)]
            files = [root / (s + ".tar.gcm") for s in stamps]
            for file in files:
                file.write_bytes(os.urandom(16))
            backup["rotate"](root, stamps, stamps, stamps[1:])
            files[1].write_bytes(b"replacement")
            backup["rotate"](root, stamps[:2] + stamps[3:], stamps[-2:], [])
            self.assertEqual([file.exists() for file in files], [True, True, True, False, True, True])

    def test_missing_inventory_rejected_before_database_restore(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "SHA256SUMS").write_text("")
            with self.assertRaises(ValueError):
                backup["check"](root, None, "pg_restore")
