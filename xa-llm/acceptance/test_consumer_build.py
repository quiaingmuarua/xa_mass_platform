"""Exercise independent artifact selection without starting Docker, Gradle or a Runtime."""
import json
from pathlib import Path
import socket
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile
from types import SimpleNamespace

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import run_consumer as c
from archives import verified_runtime
from preview_runtime import independent_ports
from standard_runtime import merge_groups, reserve_runtime_ports, runtime_exit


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

    def test_runtime_ports_stay_reserved_until_the_packaged_process_starts(self):
        http, adapter = independent_ports()
        config = SimpleNamespace(runtime_port=http, adapter_port=adapter)
        with reserve_runtime_ports(config) as reserved:
            for port in (http, adapter):
                with socket.socket() as other, self.assertRaises(OSError):
                    other.bind(("127.0.0.1", port))
            reserved.close()
            for port in (http, adapter):
                with socket.socket() as runtime:
                    runtime.bind(("127.0.0.1", port))

    def test_runtime_exit_reports_only_exit_code_and_exception_type(self):
        log = self.work / "server.log"
        log.write_bytes(b"sensitive" * 9000 + b"\nCaused by: java.lang.IllegalStateException: private\n"
                        b"Caused by: java.net.BindException: private endpoint\n")
        self.assertEqual("Packaged Runtime exited before readiness (exit=1, cause=java.net.BindException)",
                         str(runtime_exit(log, 1, "readiness")))
        log.write_bytes(b"private command arguments")
        self.assertEqual("Packaged Runtime exited before readiness (exit=-9, cause=unknown)",
                         str(runtime_exit(log, -9, "readiness")))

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

    def test_verify_host_requires_exactly_one_matching_archive_receipt_pair(self):
        for extra in ([], ["--runtime-zip", "r"], ["--preview-zip", "p", "--candidate", "c"],
                      ["--runtime-zip", "r", "--candidate", "c", "--preview-receipt", "p"],
                      ["--runtime-zip", "r", "--preview-zip", "p", "--candidate", "c"]):
            with self.subTest(args=extra), patch.object(sys, "argv", ["consumer", "verify-host", "--work-dir",
                    str(self.work), *extra]), patch.object(sys, "stderr"), self.assertRaises(SystemExit) as ex:
                c.main()
            self.assertEqual(2, ex.exception.code)

    def test_standard_input_checks_commit_archive_jar_and_required_examples(self):
        archive = self.work / "runtime.zip"
        receipt = self.work / "candidate.json"
        jar = f"lib/xa-mass-server-jvm-{self.version}.jar"
        manifest = dict(version=self.version, gitCommit=self.commit, serverJar=jar,
                        schemaVersion=6, springProfiles=["consumer"])
        import hashlib
        def package(omit=False):
            with zipfile.ZipFile(archive, "w") as z:
                root = "xa-mass-server-runtime-" + self.version + "/"
                z.writestr(root + "manifest.json", json.dumps(manifest))
                z.writestr(root + jar, "server")
                for name in ["frontend/dist/index.html", "examples/staging-ingress/staging_ingress/__main__.py",
                             "examples/consumer-business/batch-checks-configuration.json",
                             "examples/consumer-business/runtime.yaml", "examples/consumer-business/worker-groups.json",
                             "examples/xa-llm/runtime.yaml", "examples/xa-llm/worker-groups.json"]:
                    if not (omit and name.endswith("xa-llm/runtime.yaml")):
                        z.writestr(root + name, "input")
            return dict(version=self.version, gitCommit=self.commit,
                        serverJarSha256=hashlib.sha256(b"server").hexdigest(),
                        archives={"runtime": {"sha256": c.digest(archive)}})

        good = package()
        args = SimpleNamespace(runtime_zip=archive, candidate=receipt)
        c.write(receipt, good)
        root, path, actual = verified_runtime(args, self.work / "valid")
        self.assertEqual(root / jar, path)
        self.assertEqual(good["serverJarSha256"], actual["serverJarSha256"])
        for field, value in [("gitCommit", "a"*39+"b"), ("archives", {"runtime": {"sha256":"c"*64}}),
                             ("serverJarSha256", "b"*64), ("version", "4.19.0")]:
            with self.subTest(field=field), self.assertRaises(ValueError):
                c.write(receipt, dict(good, **{field:value}))
                verified_runtime(args, self.work / field)
        c.write(receipt, package(omit=True))
        with self.assertRaisesRegex(ValueError, "deployment input"):
            verified_runtime(args, self.work / "missing")

    def test_group_merge_preserves_both_and_fails_closed_on_duplicates(self):
        a, b = self.work / "a.json", self.work / "b.json"
        c.write(a, {"business": {"attributes": {"x": 1}}})
        c.write(b, {"chat-workers": {}})
        self.assertEqual({"business": {"attributes": {"x": 1}}, "chat-workers": {}}, merge_groups(a, b))
        with self.assertRaisesRegex(ValueError, "Conflicting"):
            merge_groups(a, a)
        b.write_text('{"chat-workers":{}, "chat-workers":{}}')
        with self.assertRaisesRegex(ValueError, "Duplicate"):
            merge_groups(a, b)
