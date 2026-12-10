"""Chat companion identity and recovery at the host upgrade boundary."""
import argparse
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from test_upgrade_host import _make_runtime_zip, mod
import chat_reference as bundle


class ChatUpgradeTest(unittest.TestCase):
    def setUp(self):
        context = tempfile.TemporaryDirectory()
        self.addCleanup(context.cleanup)
        self.root = Path(context.name)
        self.version, self.commit = "4.18.0", "a" * 40
        self.companion = self.root / "bundle"
        names = bundle.CONTENTS | {"worker/lib/xa-mass-chat-worker.jar"}
        for name in names:
            file = self.companion / name
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_bytes(b"fixture")
        bundle.write_json(self.companion / "compose.json", bundle.compose(self.version))
        self.manifest = {"schemaVersion": 1, "version": self.version, "gitCommit": self.commit,
                         "proof": {"runId": 789, "producerAttempt": 1, "previewAttempt": 1, "previewSha256": "b" * 64},
                         "images": {name: "sha256:" + "c" * 64 for name in bundle.MODELS},
                         "sha256": {name: bundle.digest(self.companion / name) for name in names}}
        bundle.write_json(self.companion / "manifest.json", self.manifest)

    def test_bundle_checks_identity_content_and_loaded_image_coordinates(self):
        self.assertEqual(self.manifest, bundle.verify(self.companion, self.version, self.commit))
        with self.assertRaisesRegex(ValueError, "version or commit"):
            bundle.verify(self.companion, self.version, "f" * 40)
        (self.companion / "worker/lib/xa-mass-chat-worker.jar").write_bytes(b"different")
        with self.assertRaisesRegex(ValueError, "SHA256 mismatch"):
            bundle.verify(self.companion, self.version, self.commit)

    def test_managed_units_share_one_provider_project_and_restore_previous_files(self):
        paths = self.paths()
        install = paths.current_link / "chat-reference"
        (install / "systemd").mkdir(parents=True)
        for name in bundle.SYSTEMD:
            (install / "systemd" / name).write_text("@CHAT_ROOT@/@CHAT_CONFIG@", encoding="utf-8")
        prior = paths.etc_dir / "worker-groups.json"
        original = b"{}\r\n"
        prior.write_bytes(original)
        path = paths.etc_dir / "worker.htpasswd"
        path.write_text("standing:prior-hash\n", encoding="utf-8")
        chat = mod.ChatInstallation(paths, self.companion, self.manifest,
                                    {"worker_host": "workers.example.net"}, {"chat-workers": {}}, path)
        snapshot = mod.snapshot_files(chat.files(), self.root / "snapshot")
        with patch.object(mod.subprocess, "run", return_value=subprocess.CompletedProcess([], 0, "new-hash\n", "")) as openssl, \
                patch.object(mod, "run_cmd"), patch.object(mod.shutil, "chown"):
            mod.install_chat_configuration(chat)
            mod.install_chat_configuration(chat)
        openssl.assert_called_once()
        self.assertEqual(1, path.read_text().count("xa-mass-chat-reference:"))
        self.assertEqual(bundle.read_json(chat.config / "alpha.json")["endpoint"],
                         bundle.read_json(chat.config / "beta.json")["endpoint"])
        self.assertIn(":8081", bundle.read_json(chat.config / "gamma.json")["endpoint"])
        self.assertEqual("https://workers.example.net", bundle.read_json(chat.config / "host.json")["gateway"])
        mod.restore_files(snapshot)
        self.assertEqual(original, prior.read_bytes())
        self.assertEqual("standing:prior-hash\n", path.read_text())
        self.assertFalse(chat.drop_in.exists())
        self.assertFalse((chat.config / "gateway.json").exists())

    def test_chat_start_failure_restores_runtime_and_keeps_recovery_point(self):
        paths = self.paths()
        paths.current_link.mkdir()
        start = paths.start_runtime
        start.write_text("exec java -jar /opt/old.jar\n", encoding="utf-8")
        path = paths.etc_dir / "worker.htpasswd"
        path.write_text("standing:prior-hash\n", encoding="utf-8")
        chat = mod.ChatInstallation(paths, self.companion, self.manifest,
                                    {"worker_host": "workers.example.net"}, {"chat-workers": {}}, path)
        archive = self.root / "runtime.zip"
        sha = _make_runtime_zip(archive, self.version, self.commit)
        args = argparse.Namespace(zip=archive, tag="v" + self.version, sha256=sha, dry_run=False,
                                  skip_ingress=False, skip_nginx_test=True, batch_checks_config=None,
                                  actor="test", reason="test", proof_run_id=789, proof_attempt=1,
                                  proof_job_count=18, readiness_timeout=1)
        with patch.object(Path, "is_symlink", return_value=True), \
                patch.object(mod, "plan_chat", return_value=chat), patch.object(mod, "load_chat_images"), \
                patch.object(mod, "install_chat_configuration",
                             side_effect=lambda _: path.write_text("changed\n", encoding="utf-8")), \
                patch.object(mod, "run_cmd", return_value=subprocess.CompletedProcess([], 0, "123\n", "")), \
                patch.object(mod, "switch_current") as switch, patch.object(mod, "wait_for_readiness"), \
                patch.object(mod, "wait_for_chat", side_effect=RuntimeError("test readiness failure")):
            with self.assertRaisesRegex(RuntimeError, "test readiness failure"):
                mod.cmd_upgrade(paths, args)
        self.assertEqual(2, switch.call_count)
        self.assertEqual((paths, paths.current_link.resolve()), switch.call_args.args)
        self.assertEqual("exec java -jar /opt/old.jar\n", start.read_text())
        self.assertEqual("standing:prior-hash\n", path.read_text())
        self.assertIn("previous Runtime and configuration restored", paths.operations_log.read_text())
        self.assertTrue(any(paths.backup_parent.iterdir()))
        self.assertFalse((paths.releases_dir / args.tag).exists())

    def paths(self):
        paths = mod.HostPaths(etc_dir=self.root / "etc", opt_dir=self.root / "opt",
                              var_lib_dir=self.root / "data", nginx_conf=self.root / "nginx.conf",
                              ingress_deployment_json=self.root / "etc/ingress.json",
                              backup_parent=self.root / "backup", systemd_dir=self.root / "units",
                              run_dir=self.root / "run")
        paths.etc_dir.mkdir(exist_ok=True)
        paths.start_runtime.parent.mkdir(parents=True, exist_ok=True)
        paths.ingress_deployment_json.write_text("{}", encoding="utf-8")
        return paths


if __name__ == "__main__":
    unittest.main()
