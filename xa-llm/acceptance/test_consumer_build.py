"""Exercise independent artifact selection without starting Docker, Gradle or a Runtime."""
import json
from pathlib import Path
import sys
import tempfile
import unittest
import zipfile
from types import SimpleNamespace

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import run_consumer as c


class ConsumerBuildTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.work = Path(temp.name)
        self.version, self.commit = "1.2.3", "a" * 40
        self.archive = self.work / "sdk.zip"
        base = "xa-mass-worker-sdk-" + self.version
        with zipfile.ZipFile(self.archive, "w") as z:
            z.writestr(base + "/manifest.json", json.dumps(dict(version=self.version, gitCommit=self.commit,
                                                               schemaVersion=2, repository="repository")))
            for name in c.MODULES:
                z.writestr(f"{base}/{c.module_path(name, self.version)}", name)
            for name in c.GATEWAY:
                z.writestr(f"{base}/{c.FIXTURE}/{name}", name)
        self.identity = dict(version=self.version, gitCommit=self.commit, archiveSha256=c.digest(self.archive))

    def test_rejects_wrong_sdk_before_gradle(self):
        for change in (dict(gitCommit="b" * 40), dict(archiveSha256="b" * 64)):
            with self.subTest(change=change), self.assertRaises(ValueError):
                c.sdk_contents(self.archive, dict(self.identity, **change))
        with self.assertRaises((ValueError, KeyError)):
            c.sdk_contents(self.archive, dict(self.identity, version="1.2.4"))

    def test_rejects_wrong_dependencies_gateway_or_host_bytes(self):
        _, jars, gateway = c.sdk_contents(self.archive, self.identity)
        for name in c.GATEWAY:
            path = self.work / "gateway" / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(name)
        host = self.work / "host"
        host.mkdir()
        for n in (c.JAR, c.EXAMPLE):
            (host / n).write_bytes(n.encode())
        hashes = {n: c.digest(host / n) for n in (c.JAR, c.EXAMPLE)}
        c.write(host / "manifest.json", dict(sha256=hashes))
        record = dict(sdk=self.identity, sdkJars=jars, gatewaySha256=gateway, sha256=hashes)
        receipt = self.work / "build-host.json"
        c.write(receipt, record)
        self.assertEqual(record, c.validate_build(self.work))
        for key in ("sdkJars", "gatewaySha256", "sha256"):
            c.write(receipt, dict(record, **{key: {}}))
            with self.assertRaises(ValueError):
                c.validate_build(self.work)
        c.write(receipt, record)
        (host / c.JAR).write_bytes(b"different candidate")
        with self.assertRaises(ValueError):
            c.validate_build(self.work)

    def test_sdk_and_runtime_can_have_different_commits_but_preview_receipt_must_match(self):
        other = "d" * 40
        archive = self.work / "preview.zip"
        with zipfile.ZipFile(archive, "w") as z:
            z.writestr(c.PREVIEW + "/preview-manifest.json", json.dumps(dict(gitCommit=other)))
        receipt = dict(gitCommit=other, passed=True, archiveSha256=c.digest(archive))
        self.assertEqual(other, c.preview_identity(archive, receipt)["gitCommit"])
        for change in (dict(gitCommit=self.commit), dict(passed=False), dict(archiveSha256="0" * 64)):
            with self.assertRaises(ValueError):
                c.preview_identity(archive, dict(receipt, **change))

    def test_unsafe_archive_is_not_materialized(self):
        archive = self.work / "escape.zip"
        with zipfile.ZipFile(archive, "w") as z:
            z.writestr("root/../escape", "hidden")
        with self.assertRaises(ValueError):
            c.unpack(archive, "root", self.work / "out")
        self.assertFalse((self.work / "out/escape").exists())

    def test_bad_build_cannot_leave_a_passing_verify_receipt(self):
        output = self.work / "reference"
        output.mkdir()
        c.write(output / "summary.json", dict(passed=True))
        with self.assertRaises(FileNotFoundError):
            c.verify(SimpleNamespace(work_dir=self.work))
        self.assertEqual({"passed": False, "stage": "verify-build"}, c.read(output / "summary.json"))
