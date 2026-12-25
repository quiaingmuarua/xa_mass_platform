"""Provider-only activation, recovery at the host upgrade boundary."""
from contextlib import ExitStack, redirect_stdout
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from test_upgrade_host import _make_runtime_zip, mod
import chat_reference


class ChatUpgradeTest(unittest.TestCase):
    def setUp(self):
        self.stack = ExitStack()
        self.addCleanup(self.stack.close)
        self.root = Path(self.stack.enter_context(tempfile.TemporaryDirectory()))

    def provider_fixture(self):
        paths = self.paths()
        old = paths.releases_dir / "v4.29.0" / "runtime"
        old.mkdir(parents=True)
        paths.current_link.symlink_to(old, target_is_directory=True)
        manifest = dict(version="4.29.0", gitCommit="b"*40, serverJar="runtime.jar")
        chat_reference.write_json(old / "manifest.json", manifest)
        (old / "runtime.jar").write_bytes(b"previous")
        release = dict(manifest=manifest, sha256="c"*64, jarSha256=mod.sha256_file(old/"runtime.jar"))
        chat_reference.write_json(paths.release_json, release)
        paths.start_runtime.write_text(f"exec java -jar {old}/runtime.jar\n")
        paths.nginx_conf.write_text("old\n")
        groups = ["chat-workers", "llm-host-managers"]
        chat_reference.write_json(paths.ingress_deployment_json, {"worker_groups": ["other"], "provider_groups": groups})
        chat_reference.write_json(paths.etc_dir / "worker-groups.json", {
            groups[0]: {"eventCodes": ["extension.worker.chat.turn"]},
            groups[1]: {"eventCodes": ["extension.worker.llm.host.manage"]},
        })
        self.stack.enter_context(patch.object(mod.xa_mass_db, "check", return_value={"running": True, "ready": True}))
        self.backup = self.stack.enter_context(patch.object(mod.xa_mass_db, "backup", return_value={"running": False}))
        master = self.root / "llm-master.key"
        master.write_bytes(os.urandom(32))
        master.chmod(0o600)
        llm = {k: dict(enabled=True) for k in ("consumption", "definitions", "managed-supply")}
        llm["encryption"] = {"key-file": str(master)}
        llm.update({"enabled": True, "remote-management-enabled": True,
                    "channel-id": "project-rpc-llm-personal", "candidate-count": 512})
        pool = {"dimensions": [
            {"name": "model", "source": "worker", "property-key": "chat.models", "multi-value": True, "required": True},
            {"name": "apiProvider", "source": "worker", "property-key": "llm.qualifiedApiProvider", "required": True},
        ]}
        mass = {"scenarios": {"llm": llm}, "worker-provider": {"group-ids": groups},
                "worker-assembly": {"target-pools": {"pools": {"chat-model-target": pool}}}}
        env, dropin = mod.external_files(paths)[4:]
        dropin.parent.mkdir(parents=True)
        dropin.write_text(f"[Service]\nEnvironmentFile={env}\n")
        env.write_text("SPRING_APPLICATION_JSON='" + json.dumps({"xa": {"mass": mass}}) + "'\n")
        self.mass = mass
        host = dict(authenticationMode="provider", publicAcceptance="passed", llm=dict(candidateCount=512),
                    sourcesByWorkerIdSha256={"a"*64: "retained"}, privateRecovery="separate")
        chat_reference.write_json(paths.deployment_json, dict(
            release=release, activation=dict(directory=str(old), runtimePid="123"),
            chatExternalHost=host, acceptance={"observedAt": "old"},
            configurationSha256={str(p): mod.sha256_file(p) for p in (env, dropin)}))
        archive = self.root / "candidate.zip"
        digest = _make_runtime_zip(archive, "4.30.0")
        args = mod.build_parser().parse_args(["upgrade", "--tag", "v4.30.0", "--zip", str(archive),
                                              "--sha256", digest, "--reason", "test"])
        def run(cmd, **kw):
            return subprocess.CompletedProcess(cmd, 0, "123" if "show" in cmd else "", "")
        self.commands = self.stack.enter_context(patch.object(mod, "run_cmd", side_effect=run))
        self.ready = self.stack.enter_context(patch.object(mod, "wait_for_readiness"))
        return paths, args, old

    @unittest.skipUnless(os.name == "posix", "Release Preview runs on Linux")
    def test_block_unreviewed_or_disabled_supply_before_mutation(self):
        paths, args, _ = self.provider_fixture()
        prior = chat_reference.read_json(paths.deployment_json)
        env = mod.external_files(paths)[4]
        for marker in ("basic", "unknown", None):
            prior["chatExternalHost"]["authenticationMode"] = marker
            chat_reference.write_json(paths.deployment_json, prior)
            with self.assertRaisesRegex(ValueError, "Provider"):
                mod.cmd_upgrade(paths, args)
        prior["chatExternalHost"]["authenticationMode"] = "provider"
        chat_reference.write_json(paths.deployment_json, prior)
        missing = dict(prior)
        del missing["chatExternalHost"]
        chat_reference.write_json(paths.deployment_json, missing)
        with self.assertRaisesRegex(ValueError, "Provider"):
            mod.cmd_upgrade(paths, args)
        llm = self.mass["scenarios"]["llm"]
        dims = self.mass["worker-assembly"]["target-pools"]["pools"]["chat-model-target"]["dimensions"]
        for obj, bad in ((llm, {"models": [{"id": "a"}]}), (llm, {"default-model": "a"}),
                         (llm["consumption"], {"enabled": False}), (llm["definitions"], {"enabled": False}),
                         (llm["managed-supply"], {"directory": "relative"}), (llm, {"usage-enabled": False}),
                         (llm, {"remote-management-enabled": "true"}), (dims[1], {"property-key": "llm.apiProvider"}),
                         (self.mass["worker-provider"], {"group-ids": ["chat-workers"]})):
            with patch.dict(obj, bad):
                env.write_text("SPRING_APPLICATION_JSON='" + json.dumps({"xa": {"mass": self.mass}}) + "'\n")
                prior["configurationSha256"][str(env)] = mod.sha256_file(env)
                chat_reference.write_json(paths.deployment_json, prior)
                with self.assertRaisesRegex(ValueError, "Check ") as failure:
                    mod.cmd_upgrade(paths, args)
                if obj is llm["consumption"]:
                    self.assertIn("llm.consumption.enabled", str(failure.exception))
        with redirect_stdout(io.StringIO()):
            status = mod.cmd_preflight(paths)
        self.assertFalse(status["canUpgrade"])
        self.assertIn("llmUpgradeBlocker", status)
        self.assertFalse(paths.backup_parent.exists())
        self.assertFalse(any("stop" in c.args[0] for c in self.commands.call_args_list))

    @unittest.skipUnless(os.name == "posix", "Release Preview runs on Linux")
    def test_missing_recovery_point_blocks_direct_activation(self):
        paths, args, _ = self.provider_fixture()
        record = chat_reference.read_json(paths.deployment_json)
        record["chatExternalHost"]["recoveryPoint"] = "upgrade-4.29.0-20250101T000000Z"
        chat_reference.write_json(paths.deployment_json, record)
        with self.assertRaisesRegex(ValueError, "recovery point"):
            mod.cmd_upgrade(paths, args)
        self.assertFalse(paths.backup_parent.exists())

    @unittest.skipUnless(os.name == "posix", "Release Preview runs on Linux")
    def test_supply_and_manager_requirements_follow_the_retained_deployment(self):
        paths, args, _ = self.provider_fixture()
        prior = chat_reference.read_json(paths.deployment_json)
        env = mod.external_files(paths)[4]
        llm = self.mass["scenarios"]["llm"]
        args.dry_run = True

        def preview():
            env.write_text("SPRING_APPLICATION_JSON='" + json.dumps({"xa": {"mass": self.mass}}) + "'\n")
            prior["configurationSha256"][str(env)] = mod.sha256_file(env)
            chat_reference.write_json(paths.deployment_json, prior)
            with redirect_stdout(io.StringIO()):
                status = mod.cmd_preflight(paths)
                result = mod.cmd_upgrade(paths, args)
            self.assertTrue(status["canUpgrade"])
            self.assertEqual(status["llmChecks"], result["llmChecks"])
            return result["llmChecks"]

        del llm["remote-management-enabled"]
        del llm["managed-supply"]
        self.mass["worker-provider"] = {"group-id": "chat-workers"}
        ingress = {"worker_groups": ["other"], "provider_group": "chat-workers"}
        chat_reference.write_json(paths.ingress_deployment_json, ingress)
        chat_reference.write_json(paths.etc_dir / "worker-groups.json",
                                  {"chat-workers": {"eventCodes": ["extension.worker.chat.turn"]}})
        self.assertEqual(preview(), ["remote-supply"])
        llm["remote-management-enabled"] = True
        with self.assertRaisesRegex(ValueError, "Provider groups"):
            preview()
        del llm["remote-management-enabled"]
        ingress["worker_groups"].append("chat-workers")
        chat_reference.write_json(paths.ingress_deployment_json, ingress)
        with self.assertRaisesRegex(ValueError, "Provider groups"):
            preview()
        del self.mass["worker-provider"]
        prior["chatExternalHost"].pop("authenticationMode")
        prior["chatExternalHost"].pop("sourcesByWorkerIdSha256")
        chat_reference.write_json(paths.ingress_deployment_json, {"worker_groups": ["other"]})
        with self.assertRaisesRegex(ValueError, "supply"):
            preview()
        llm["built-in-host-file"] = str(self.root / "builtin.json")
        with self.assertRaisesRegex(ValueError, "supply"):
            preview()
        llm["managed-supply"] = dict(enabled=True)
        with self.assertRaisesRegex(ValueError, "supply"):
            preview()
        del llm["built-in-host-file"]
        with patch.dict(llm["encryption"], {"key-file": str(self.root / "absent")}):
            with self.assertRaisesRegex(ValueError, "master key"):
                preview()
        self.assertEqual(preview(), ["managed-supply"])
        self.assertFalse(paths.backup_parent.exists())

    @unittest.skipUnless(os.name == "posix", "Release Preview runs on Linux")
    def test_provider_upgrade_retains_identity_and_rolls_back(self):
        paths, args, old = self.provider_fixture()
        prior = chat_reference.read_json(paths.deployment_json)
        env, dropin = mod.external_files(paths)[4:]
        config = {p: p.read_bytes() for p in (env, dropin, paths.ingress_deployment_json)}
        args.dry_run = True
        env.write_text("changed")
        with self.assertRaisesRegex(ValueError, "fingerprinted"):
            mod.cmd_upgrade(paths, args)
        env.write_bytes(config[env])
        preview = mod.cmd_upgrade(paths, args)
        self.assertEqual(preview["authenticationMode"], "provider")
        self.assertTrue(preview["personalConsumption"])
        self.assertEqual(preview["llmChecks"], ["managed-supply", "remote-supply", "remote-management"])
        self.assertFalse(paths.backup_parent.exists())
        self.assertEqual(paths.current_link.resolve(), old)
        args.dry_run = False
        result = mod.cmd_upgrade(paths, args)
        for p, data in config.items():
            self.assertEqual(p.read_bytes(), data)
        self.assertFalse(any(c.args[0][0] in ("docker", "ssh") for c in self.commands.call_args_list))
        current = chat_reference.read_json(paths.deployment_json)
        args.backup_dir = Path(result["backupDirectory"])
        self.assertEqual(current["chatExternalHost"], dict(prior["chatExternalHost"],
                         publicAcceptance="pending", recoveryPoint=args.backup_dir.name))
        self.assertNotIn("acceptance", current)
        self.assertEqual(current["activation"]["llmChecks"], preview["llmChecks"])
        with self.assertRaisesRegex(ValueError, "pending"):
            mod.cmd_upgrade(paths, args)
        args.keep_tag = args.tag
        with self.assertRaisesRegex(ValueError, "accepted activation"):
            mod.cmd_cleanup(paths, args)
        mod.cmd_rollback(paths, args)
        self.assertEqual(paths.current_link.resolve(), old)
        self.assertEqual(chat_reference.read_json(paths.deployment_json), prior)
        self.assertEqual(paths.nginx_conf.read_text(), "old\n")
        with self.assertRaises(ValueError):
            mod.cmd_rollback(paths, args)

    @unittest.skipUnless(os.name == "posix", "Release Preview runs on Linux")
    def test_provider_failed_activation_restores_original(self):
        paths, args, old = self.provider_fixture()
        prior = paths.deployment_json.read_bytes()
        self.ready.side_effect = [RuntimeError("not ready"), None]
        with self.assertRaisesRegex(RuntimeError, "not ready"):
            mod.cmd_upgrade(paths, args)
        self.assertEqual(paths.current_link.resolve(), old)
        self.assertEqual(paths.deployment_json.read_bytes(), prior)
        self.assertEqual(self.ready.call_count, 2)
        self.assertIn("previous Runtime and configuration restored", paths.operations_log.read_text())


    @unittest.skipUnless(os.name == "posix", "Release Preview runs on Linux")
    def test_external_handoff_from_activation_through_accept_and_cleanup(self):
        self.handoff(management=True)

    @unittest.skipUnless(os.name == "posix", "Release Preview runs on Linux")
    def test_remote_supply_without_manager_can_be_accepted(self):
        self.handoff(management=False)

    def handoff(self, *, management):
        paths, args, _ = self.provider_fixture()
        if not management:
            env = mod.external_files(paths)[4]
            settings = self.mass["scenarios"]["llm"]
            del settings["remote-management-enabled"], settings["managed-supply"]
            env.write_text("SPRING_APPLICATION_JSON='" + json.dumps({"xa": {"mass": self.mass}}) + "'\n")
            prior = chat_reference.read_json(paths.deployment_json)
            prior["configurationSha256"][str(env)] = mod.sha256_file(env)
            chat_reference.write_json(paths.deployment_json, prior)
        result = mod.cmd_upgrade(paths, args)
        backup = Path(result["backupDirectory"])
        deployment = chat_reference.read_json(paths.deployment_json)
        verification = self.root / "report.json"
        target = dict(version="4.30.0", commit="a"*40, activatedAt=deployment["activation"]["activatedAt"],
                      runtimePid="123", archiveSha256=args.sha256, recoveryPoint=backup.name)
        good = dict(verifiedAt=mod.utc_now(), target=target, passed=True, failures=[],
                    nginx={"ok": True}, llm=dict(passed=True, platformDiscoveryDenied=True, verifiedCalls=["native","playground"],
                                  journeySha256="f"*64, registeredManagers=2, reviewedSupply=True,
                                  llmChecks=deployment["activation"]["llmChecks"]))
        if not management:
            self.assertEqual(good["llm"]["llmChecks"], ["remote-supply"])
            del good["llm"]["registeredManagers"]
        accept = mod.build_parser().parse_args(["accept", "--commit", target["commit"], "--tag", args.tag,
                 "--backup-dir", str(backup), "--verify-report", str(verification), "--canary-run-id", "456",
                 "--verified-workers", "1", "--business-verified"])
        with redirect_stdout(io.StringIO()) as out:
            self.assertTrue(mod.cmd_preflight(paths)["canRollback"])
            self.assertNotIn("SPRING_APPLICATION_JSON", out.getvalue())
            if management:
                chat_reference.write_json(verification, dict(good, llm=dict(good["llm"], registeredManagers=0)))
                with self.assertRaises(ValueError):
                    mod.cmd_accept(paths, accept)
            for change in (dict(llm={"passed": True}), dict(llm=dict(good["llm"], reviewedSupply=False)),
                           dict(llm=dict(good["llm"], llmChecks=["managed-supply", "remote-supply"])),
                           dict(llm=dict(good["llm"], verifiedCalls=["native"])),
                           dict(llm=dict(good["llm"], platformDiscoveryDenied=False)), dict(passed=False), dict(target=dict(target, commit="b"*40)),
                           dict(verifiedAt="2001-01-01T00:00:00Z"), dict(llm={"passed": False}),
                           dict(target=dict(target, recoveryPoint="foreign"))):
                chat_reference.write_json(verification, dict(good, **change))
                with self.assertRaises(ValueError):
                    mod.cmd_accept(paths, accept)
            self.assertEqual(deployment, chat_reference.read_json(paths.deployment_json))
            chat_reference.write_json(verification, good)
            jar = paths.current_link / deployment["release"]["manifest"]["serverJar"]
            original = jar.read_bytes()
            jar.write_bytes(b"changed")
            with self.assertRaises(ValueError):
                mod.cmd_accept(paths, accept)
            jar.write_bytes(original)
            mod.append_operation_log(paths.operations_log, "start", "other", "test", "test")
            with self.assertRaises(ValueError):
                mod.cmd_accept(paths, accept)
            mod.append_operation_log(paths.operations_log, "done", "other", "test", "test")
            mod.cmd_accept(paths, accept)
            before = paths.operations_log.read_bytes()
            mod.cmd_accept(paths, accept)
            self.assertEqual(before, paths.operations_log.read_bytes())
            accept.canary_run_id += 1
            with self.assertRaisesRegex(ValueError, "Conflicting"):
                mod.cmd_accept(paths, accept)
            self.assertTrue(mod.cmd_preflight(paths)["canCleanup"])
            with self.assertRaisesRegex(ValueError, "recovery point"):
                mod.cmd_upgrade(paths, args)
            self.assertTrue(backup.exists())
            args.keep_tag = args.tag
            args.backup_dir = backup
            unrelated = paths.releases_dir / "v4.17.0"
            unrelated.mkdir()
            mod.cmd_cleanup(paths, args)
            self.assertTrue(unrelated.exists())
            self.assertTrue(mod.cmd_preflight(paths)["canUpgrade"])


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
