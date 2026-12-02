"""Unit tests for distribution/server/upgrade_host.py (offline, isolated tmpdir)."""
from __future__ import annotations

from contextlib import closing
import hashlib
import importlib.util
import json
from pathlib import Path
import sqlite3
import sys
import tempfile
import unittest
import zipfile

DISTRIBUTION_SERVER = Path(__file__).resolve().parents[3]


def _load_module():
    spec = importlib.util.spec_from_file_location("upgrade_host", DISTRIBUTION_SERVER / "upgrade_host.py")
    module = importlib.util.module_from_spec(spec)
    assert spec and spec.loader
    sys.modules["upgrade_host"] = module
    spec.loader.exec_module(module)
    return module


mod = _load_module()


def _make_runtime_zip(path: Path, version: str, commit: str = "a" * 40) -> str:
    root = f"xa-mass-server-runtime-{version}"
    manifest = {
        "schemaVersion": 6,
        "version": version,
        "gitCommit": commit,
        "serverJar": f"lib/xa-mass-server-jvm-{version}.jar",
        "javaVersion": 21,
        "defaultSpringProfile": "default",
        "springProfiles": ["default", "consumer", "preview"],
        "frontendIncluded": True,
    }
    renderer_pkg = (
        "import argparse, pathlib\n"
        "p = argparse.ArgumentParser()\n"
        "p.add_argument('cmd'); p.add_argument('--config'); p.add_argument('--output')\n"
        "a = p.parse_args()\n"
        "pathlib.Path(a.output).write_text('# rendered-v" + version + "\\n', encoding='utf-8')\n"
    )
    with zipfile.ZipFile(path, "w") as zf:
        zf.writestr(f"{root}/manifest.json", json.dumps(manifest))
        zf.writestr(f"{root}/lib/xa-mass-server-jvm-{version}.jar", b"fake-jar")
        zf.writestr(f"{root}/examples/staging-ingress/staging_ingress/__init__.py", "")
        zf.writestr(f"{root}/examples/staging-ingress/staging_ingress/__main__.py", renderer_pkg)
    return hashlib.sha256(path.read_bytes()).hexdigest()


class UpgradeHostTest(unittest.TestCase):
    def test_open_operations_lock_detection(self):
        with tempfile.TemporaryDirectory() as tmp:
            log = Path(tmp) / "operations.log"
            log.write_text(
                "2026-12-01T10:00:00Z | start | op-1 | first | alice\n"
                "2026-12-01T10:05:00Z | done | op-1 | finished | alice\n"
                "2026-12-01T11:00:00Z | start | op-2 | in-flight | bob\n",
                encoding="utf-8",
            )
            self.assertEqual(["op-2"], mod.find_open_operations(log))
            mod.append_operation_log(log, "done", "op-2", "closed | safely", "bob")
            self.assertEqual([], mod.find_open_operations(log))

    def test_verify_archive_rejects_wrong_sha_or_version(self):
        with tempfile.TemporaryDirectory() as tmp:
            zip_path = Path(tmp) / "runtime.zip"
            sha = _make_runtime_zip(zip_path, "4.9.0")
            manifest = mod.verify_archive(zip_path, "v4.9.0", sha)
            self.assertEqual("4.9.0", manifest["version"])
            with self.assertRaisesRegex(ValueError, "SHA256 mismatch"):
                mod.verify_archive(zip_path, "v4.9.0", "0" * 64)
            with self.assertRaisesRegex(ValueError, "Missing"):
                mod.verify_archive(zip_path, "v4.9.1", sha)

    def test_sqlite_wal_online_backup_and_quick_check(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "control-plane.sqlite"
            dst = Path(tmp) / "backup" / "control-plane.sqlite"
            with closing(sqlite3.connect(src)) as conn:
                conn.execute("PRAGMA journal_mode=WAL")
                conn.execute("CREATE TABLE t (id INTEGER PRIMARY KEY, name TEXT)")
                conn.execute("INSERT INTO t VALUES (1, 'canary')")
                conn.commit()
            mod.backup_sqlite_database(src, dst)
            self.assertEqual("ok", mod.quick_check_sqlite(dst))
            with closing(sqlite3.connect(dst)) as conn:
                self.assertEqual([(1, "canary")], conn.execute("SELECT id, name FROM t").fetchall())

    def test_rewrite_start_runtime_script(self):
        original = (
            "#!/bin/bash\nexec /usr/bin/java -Xmx3g \\\n"
            "  -jar /opt/xa-mass/releases/v4.8.1/xa-mass-server-runtime-4.8.1/lib/xa-mass-server-jvm-4.8.1.jar \\\n"
            "  --spring.profiles.active=consumer\n"
        )
        rewritten = mod.rewrite_start_runtime_script(
            original,
            Path("/opt/xa-mass/releases/v4.9.0/xa-mass-server-runtime-4.9.0/lib/xa-mass-server-jvm-4.9.0.jar"),
        )
        self.assertIn("xa-mass-server-jvm-4.9.0.jar", rewritten)
        self.assertNotIn("4.8.1", rewritten)

    def test_dry_run_validates_archive_and_ingress_diff_without_mutating_host(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            etc = root / "etc"
            opt = root / "opt"
            var_lib = root / "var_lib"
            (etc / "ingress").mkdir(parents=True)
            (opt / "bin").mkdir(parents=True)
            (opt / "releases").mkdir(parents=True)
            var_lib.mkdir(parents=True)

            (etc / "operations.log").write_text("", encoding="utf-8")
            (etc / "ingress" / "deployment.json").write_text("{}", encoding="utf-8")
            nginx_conf = root / "nginx.conf"
            nginx_conf.write_text("# rendered-v4.8.1\n", encoding="utf-8")
            start_rt = opt / "bin" / "start-runtime"
            start_rt.write_text("#!/bin/bash\nexec java -jar /opt/old.jar\n", encoding="utf-8")

            zip_path = root / "xa-mass-server-runtime-4.9.0.zip"
            sha = _make_runtime_zip(zip_path, "4.9.0")

            rc = mod.main(
                [
                    "--etc-dir", str(etc),
                    "--opt-dir", str(opt),
                    "--var-lib-dir", str(var_lib),
                    "--nginx-conf", str(nginx_conf),
                    "--ingress-config", str(etc / "ingress" / "deployment.json"),
                    "--backup-parent", str(root / "backups"),
                    "upgrade",
                    "--tag", "v4.9.0",
                    "--zip", str(zip_path),
                    "--sha256", sha,
                    "--reason", "dry-run test",
                    "--dry-run",
                    "--skip-nginx-test",
                ]
            )
            self.assertEqual(0, rc)
            # Confirm zero live files were mutated
            self.assertEqual("# rendered-v4.8.1\n", nginx_conf.read_text(encoding="utf-8"))
            self.assertFalse((opt / "releases" / "v4.9.0").exists())
            self.assertEqual("", (etc / "operations.log").read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()
