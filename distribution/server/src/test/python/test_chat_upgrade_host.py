"""Chat companion identity and recovery at the host upgrade boundary."""
import argparse
from contextlib import redirect_stdout
import io
import json
import sqlite3
from contextlib import closing
import os
from pathlib import Path
from stat import S_IMODE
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

    def test_private_transfer_installs_worker_readable_files_and_verifies_images(self):
        paths = self.paths()
        chat = mod.ChatInstallation(paths, self.companion, self.manifest, {}, {}, self.root / "worker.json")
        extracted = self.root / "extracted"
        extracted.mkdir()
        self.companion.chmod(0o700)
        (self.companion / "start-worker.py").chmod(0o600)
        with patch.object(mod, "run_cmd") as commands, \
                patch.object(mod.shutil, "chown", autospec=True) as chown, \
                patch.object(bundle, "image_identity", return_value="sha256:" + "c" * 64):
            mod.load_chat_images(chat, extracted)
        installed = extracted / "chat-reference"
        chown.assert_any_call(installed, user="root", group="xa-mass")
        chown.assert_any_call(installed / "start-worker.py", user="root", group="xa-mass")
        if os.name == "posix":
            self.assertEqual(0o750, S_IMODE(installed.stat().st_mode))
            self.assertEqual(0o640, S_IMODE((installed / "start-worker.py").stat().st_mode))
        self.assertEqual("load", commands.call_args_list[0].args[0][1])
        self.assertEqual("config", commands.call_args.args[0][-2])

    def test_managed_units_share_one_provider_project_and_restore_previous_files(self):
        paths = self.paths()
        install = paths.current_link / "chat-reference"
        (install / "systemd").mkdir(parents=True)
        for name in bundle.SYSTEMD:
            (install / "systemd" / name).write_text("@CHAT_ROOT@/@CHAT_CONFIG@", encoding="utf-8")
        prior = paths.etc_dir / "worker-groups.json"
        original = b"{}\r\n"
        prior.write_bytes(original)
        path = paths.etc_dir / "worker.json"
        bundle.write_json(path, {"keyId": "standing-host", "secret": "synthetic"})
        source_before = path.read_bytes()
        chat = mod.ChatInstallation(paths, self.companion, self.manifest,
                                    {"worker_host": "workers.example.net"}, {"chat-workers": {}}, path)
        snapshot = mod.snapshot_files(chat.files(), self.root / "snapshot")
        with patch.object(mod, "run_cmd"), patch.object(mod.shutil, "chown", autospec=True):
            mod.install_chat_configuration(chat)
            mod.install_chat_configuration(chat)
        self.assertEqual(source_before, path.read_bytes())
        self.assertEqual(source_before, (chat.config / "gateway.json").read_bytes())
        self.assertEqual(bundle.read_json(chat.config / "alpha.json")["endpoint"],
                         bundle.read_json(chat.config / "beta.json")["endpoint"])
        self.assertIn(":8081", bundle.read_json(chat.config / "gamma.json")["endpoint"])
        self.assertEqual("https://workers.example.net", bundle.read_json(chat.config / "host.json")["gateway"])
        mod.restore_files(snapshot)
        self.assertEqual(original, prior.read_bytes())
        self.assertEqual(source_before, path.read_bytes())
        self.assertFalse(chat.drop_in.exists())
        self.assertFalse((chat.config / "gateway.json").exists())

    def test_chat_start_failure_restores_runtime_and_keeps_recovery_point(self):
        paths = self.paths()
        paths.current_link.mkdir()
        start = paths.start_runtime
        start.write_text("exec java -jar /opt/old.jar\n", encoding="utf-8")
        path = paths.etc_dir / "worker-groups.json"
        path.write_text("{}\n", encoding="utf-8")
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
        self.assertEqual("{}\n", path.read_text())
        self.assertIn("previous Runtime and configuration restored", paths.operations_log.read_text())
        self.assertTrue(any(paths.backup_parent.iterdir()))
        self.assertFalse((paths.releases_dir / args.tag).exists())

    def test_offline_sms_retirement_preserves_users_other_grants_and_safe_restore(self):
        paths = self.paths()
        paths.var_lib_dir.mkdir()
        paths.backup_parent.mkdir()
        database = paths.var_lib_dir / "control-plane.sqlite"
        original = '["console.view", "sms.use", "messages.use"]'
        with closing(sqlite3.connect(database)) as db:
            db.execute("CREATE TABLE cp_roles(role_id TEXT PRIMARY KEY, permissions_json TEXT)")
            db.execute("CREATE TABLE cp_users(user_id TEXT, access_key_sha256 TEXT)")
            db.execute("INSERT INTO cp_users VALUES('existing', 'preserve')")
            db.execute("INSERT INTO cp_roles VALUES('admin', ?)", (original,))
            db.commit()
            mod.retire_sms_permission(paths, paths.backup_parent)
            self.assertEqual(["console.view", "messages.use"],
                             json.loads(db.execute("SELECT permissions_json FROM cp_roles").fetchone()[0]))
            mod.retire_sms_permission(paths, paths.backup_parent, restore=True)
            self.assertEqual(original, db.execute("SELECT permissions_json FROM cp_roles").fetchone()[0])
            db.execute("UPDATE cp_roles SET permissions_json='[]'")
            db.commit()
            with self.assertRaisesRegex(ValueError, "Role changed"):
                mod.retire_sms_permission(paths, paths.backup_parent, restore=True)
            self.assertEqual([("existing", "preserve")], db.execute("SELECT * FROM cp_users").fetchall())

    def test_explicit_stop_accepts_only_known_java_exit_for_the_original_pid(self):
        worker = mod.LOCAL_CHAT[0]
        for failed, pid, status, current, accepted in [
            (worker, 42, 143, 0, True),
            (worker, 42, 1, 0, False),
            (worker, 43, 143, 0, False),
            (worker, 42, 143, 42, False),
            ("xa-mass-chat-providers.service", 42, 143, 0, False),
        ]:
            resets = []

            def systemctl(cmd, **kwargs):
                out = ""
                if cmd[1] == "show":
                    out = "42" if "--value" in cmd else (
                        f"MainPID={current}\nExecMainPID={pid}\nExecMainStatus={status}\nResult=exit-code")
                elif cmd[1] == "is-active":
                    out = "failed" if cmd[2] == failed and not resets else "inactive"
                elif cmd[1] == "reset-failed":
                    resets.append(cmd[2])
                return subprocess.CompletedProcess(cmd, 0, out, "")

            with self.subTest(unit=failed, pid=pid, status=status, current=current), \
                    patch.object(mod, "run_cmd", side_effect=systemctl):
                if accepted:
                    mod.stop_local_chat()
                else:
                    with self.assertRaisesRegex(RuntimeError, "did not stop"):
                        mod.stop_local_chat()
                self.assertEqual([worker] if accepted else [], resets)

    def test_private_model_candidate_preserves_routes_and_registration(self):
        source, output = self.root / "worker.json", self.root / "worker.candidate.json"
        config = self.migration_fixture()
        bundle.write_json(source, config)
        original = source.read_bytes()
        report = bundle.migrate_model_ids(source, output)
        self.assertEqual(original, source.read_bytes())
        if os.name == "posix":
            self.assertEqual(S_IMODE(output.stat().st_mode), 0o600)
        self.assertEqual(report["maxParallel"], {"google-free": 1, "github-copilot": 2})
        self.assertNotIn("private-marker", json.dumps(report))
        actual = bundle.read_json(output)
        self.assertEqual(actual["providers"]["other"], config["providers"]["other"])
        for provider, (old, new, _) in bundle.MODEL_CUTOVER.items():
            instance = actual["providers"][provider]
            self.assertEqual(instance["models"], [new])
            channel = actual["apiProviders"][instance["apiProvider"]]
            self.assertEqual(channel["modelMapping"], {new: old})
            instance["models"] = [old]
        inline = actual["providers"]["github-copilot"]
        local = actual["apiProviders"].pop(inline.pop("apiProvider"))
        inline["endpoint"] = local["endpoint"]
        actual["apiProviders"]["original"]["modelMapping"] = config["apiProviders"]["original"]["modelMapping"]
        self.assertEqual(actual, config)
        saved = output.read_bytes()
        for path in (source, output, self.root / "private-marker.key", self.root / "state.json",
                     self.root / "runtime.json", self.root / "nonexistent" / "different.json"):
            with self.assertRaises(ValueError):
                bundle.migrate_model_ids(source, path)
        self.assertEqual(saved, output.read_bytes())
        with self.assertRaises(ValueError):
            bundle.migrate_model_ids(output, self.root / "second.json")

    @staticmethod
    def migration_fixture():
        return dict(hostKey="fixture", runtimeApiBaseUrl="https://private-marker.invalid",
                    gatewayCredentialFile="runtime.json", statusFile="state.json",
                    apiProviders={"original": dict(endpoint="https://private-marker.invalid/v1/messages",
                        authentication="x-api-key", modelMapping={"google/models/gemini-3.1-flash-lite":
                                                                  "google/models/gemini-3.1-flash-lite"})},
                    providers={
                        "github-copilot": dict(endpoint="http://127.0.0.1:10001/v1/messages", awaitHealth=False,
                                              models=["copilot/claude-haiku-4.5"], maxParallel=2,
                                              clientWorkerKeys=["private-marker-one", "private-marker-two"]),
                        "google-free": dict(apiProvider="original", apiKeyFile="private-marker.key",
                                           models=["google/models/gemini-3.1-flash-lite"], maxParallel=1),
                        "other": dict(endpoint="http://127.0.0.1:10002/v1/messages", models=["other"], maxParallel=1)})

    def test_reject_unreviewed_routes_without_leaking_or_creating_candidates(self):
        source, output = self.root / "worker.json", self.root / "worker.candidate.json"
        old, new, _ = bundle.MODEL_CUTOVER["google-free"]
        for mutate in (
                lambda c: c.update(unknown="private-marker"),
                lambda c: c.update(providerAccessKeyFile="private-marker"),
                lambda c: c["providers"].pop("google-free"),
                lambda c: c["providers"]["other"].update(models=[new]),
                lambda c: c["providers"]["other"].update(models=[old]),
                lambda c: c["providers"]["github-copilot"].update(apiKeys="private-marker"),
                lambda c: c["providers"]["github-copilot"].update(apiKeys=["private-marker"]*2),
                lambda c: c["providers"]["google-free"].update(models=[old, old]),
                lambda c: c["providers"]["google-free"].pop("apiKeyFile"),
                lambda c: c["providers"]["github-copilot"].update(authentication="none"),
                lambda c: c["apiProviders"].update({"github-copilot": {}}),
                lambda c: c["apiProviders"]["original"].update(definitionId="private-marker", definitionRevision=1),
                lambda c: c["apiProviders"]["original"]["modelMapping"].update({old: "private-marker"}),
                lambda c: c["apiProviders"]["original"]["modelMapping"].update({"another": new}),
                lambda c: c["apiProviders"]["original"]["modelMapping"].update({new: old}),
                lambda c: c["apiProviders"]["original"].update(unknown=True)):
            with self.subTest(mutate=mutate):
                config = self.migration_fixture()
                mutate(config)
                bundle.write_json(source, config)
                saved = source.read_bytes()
                with self.assertRaises(ValueError) as caught:
                    bundle.migrate_model_ids(source, output)
                self.assertNotIn("private-marker", str(caught.exception))
                self.assertFalse(output.exists())
                self.assertEqual(saved, source.read_bytes())
        source.write_text('{"providers":{"a":"private-marker","a":{}}}')
        with self.assertRaisesRegex(ValueError, "duplicate"):
            bundle.migrate_model_ids(source, output)
        self.assertFalse(output.exists())

    def test_model_rename_is_a_closed_pair(self):
        a, b = bundle.MODEL_RENAMES
        target = bundle.MODEL_RENAMES[a]
        rows = [{"from": old, "to": new} for old, new in bundle.MODEL_RENAMES.items()]
        for models, changes in (
                ([{"id": a}], rows), ([{"id": a}, {"id": a}, {"id": b}], rows),
                ([{"id": a}, {"id": b}, {"id": target}], rows),
                ([{"id": a}, {"id": b, "aliases": [target]}], rows),
                ([{"id": a, "model-provider": "other"}, {"id": b}], rows),
                ([{"id": a}, {"id": b}], rows[:1]),
                ([{"id": a}, {"id": b}], [rows[0], rows[0]]),
                ([{"id": a}, {"id": b}], [rows[0], dict(rows[1], to=target)]),
                ([{"id": a}, {"id": b}], [rows[0], dict(rows[1], to="arbitrary")]),
                ([{"id": a}, {"id": b}], [rows[0], {**rows[1], "coding-only": False}])):
            with self.assertRaises(ValueError):
                bundle.rename_catalog({"enabled": True, "channel-id": "channel", "default-model": a,
                                       "models": models}, changes)

    @unittest.skipUnless(os.name == "posix", "Release Preview runs on Linux")
    def test_model_rename_dry_run_activation_and_restore(self):
        paths, args, _ = self.external_fixture()
        mod.cmd_upgrade(paths, args)
        prior = bundle.read_json(paths.deployment_json)
        a, b = bundle.MODEL_RENAMES
        original = {"enabled": True, "channel-id": "existing", "candidate-count": 32,
                    "default-model": b, "models": [{"id": a, "model-provider": "Anthropic",
                        "aliases": ["original-alias"], "allowed-user-ids": ["alice"]},
                        {"id": "unchanged", "coding-only": True}, {"id": b}]}
        host = prior["chatExternalHost"]
        host.update(publicAcceptance="passed", sourcesByWorkerIdSha256={"source": "kept"},
                    llm=dict(defaultModel=b, channelId="existing", modelCount=3, aliasCount=1))
        env = mod.external_files(paths)[4]
        declaration = json.loads(json.dumps(bundle.RUNTIME_OVERRIDES))
        declaration["xa"]["mass"]["scenarios"]["llm"] = original
        before = "SPRING_APPLICATION_JSON='" + json.dumps(declaration) + "'\n"
        env.write_text(before)
        prior["configurationSha256"][str(env)] = mod.sha256_file(env)
        bundle.write_json(paths.deployment_json, prior)
        args.tag, args.zip = "v4.29.0", self.root / "candidate.zip"
        args.sha256 = _make_runtime_zip(args.zip, "4.29.0")
        args.llm_config = self.root / "renames.json"
        migration = dict(modelRenames=[{"from": k, "to": v} for k, v in bundle.MODEL_RENAMES.items()])
        bundle.write_json(args.llm_config, dict(migration, models=[]))
        with self.assertRaises(ValueError):
            mod.llm_overlay(paths, prior, args.llm_config)
        bundle.write_json(args.llm_config, migration)
        for field, invalid in (("aliasCount", 0), ("candidateCount", 1), ("channelId", "other"),
                               ("defaultModel", a), ("modelCount", 4)):
            with patch.dict(host["llm"], {field: invalid}), self.assertRaises(ValueError):
                mod.llm_overlay(paths, prior, args.llm_config)
        args.dry_run = True
        preview = mod.cmd_upgrade(paths, args)["llm"]
        self.assertEqual(preview["modelRenames"], bundle.MODEL_RENAMES)
        self.assertEqual(env.read_text(), before)
        args.dry_run = False
        result = mod.cmd_upgrade(paths, args)
        actual = json.loads(env.read_text().split("'", 1)[1][:-2])
        expected = json.loads(json.dumps(declaration))
        llm = expected["xa"]["mass"]["scenarios"]["llm"]
        llm["default-model"] = bundle.MODEL_RENAMES[b]
        llm["models"][0]["id"] = bundle.MODEL_RENAMES[a]
        llm["models"][2]["id"] = bundle.MODEL_RENAMES[b]
        self.assertEqual(actual, expected)
        record = bundle.read_json(paths.deployment_json)["chatExternalHost"]
        self.assertEqual(record["llm"]["defaultModel"], llm["default-model"])
        self.assertEqual(record["sourcesByWorkerIdSha256"], host["sourcesByWorkerIdSha256"])
        args.backup_dir = Path(result["backupDirectory"])
        mod.cmd_rollback(paths, args)
        self.assertEqual(env.read_text(), before)
        self.assertEqual(bundle.read_json(paths.deployment_json), prior)
        args.tag, args.zip = "v4.30.0", self.root / "failed.zip"
        args.sha256 = _make_runtime_zip(args.zip, "4.30.0")
        self.ready.side_effect = [RuntimeError("not ready"), None]
        with self.assertRaisesRegex(RuntimeError, "not ready"):
            mod.cmd_upgrade(paths, args)
        self.assertEqual(env.read_text(), before)
        self.assertEqual(bundle.read_json(paths.deployment_json), prior)

    def external_fixture(self):
        paths = self.paths()
        old = paths.releases_dir / "v4.18.0" / "runtime"
        root = old / "chat-reference"
        root.mkdir(parents=True)
        (root / "systemd").mkdir()
        (root / "runtime.env").write_text(
            "SPRING_APPLICATION_JSON='" + json.dumps(bundle.RUNTIME_OVERRIDES, separators=(",", ":")) + "'\n")
        for file in mod.external_files(paths)[6:]:
            file.parent.mkdir(exist_ok=True, parents=True)
            (root / "systemd" / file.name).write_text("@CHAT_ROOT@/runtime.env")
            file.write_text(str(paths.current_link / "chat-reference/runtime.env"))
        files = {p.relative_to(root).as_posix(): mod.sha256_file(p) for p in root.rglob("*") if p.is_file()}
        bundle.write_json(root / "manifest.json", {"sha256": files})
        bundle.write_json(paths.deployment_json, {"chatReference": {
            "manifestSha256": mod.sha256_file(root / "manifest.json")}})
        bundle.write_json(paths.ingress_deployment_json, {"worker_groups": ["chat-workers"], "provider_group": "others"})
        bundle.write_json(paths.etc_dir / "worker-groups.json",
                          {"chat-workers": {"eventCodes": ["extension.worker.chat.turn"]}})
        paths.current_link.symlink_to(old, target_is_directory=True)
        paths.start_runtime.write_text("exec java -jar /old.jar\n")
        paths.nginx_conf.write_text("old\n")
        archive = self.root / "runtime.zip"
        h = _make_runtime_zip(archive, "4.20.0")
        args = mod.build_parser().parse_args(["upgrade", "--tag", "v4.20.0", "--zip", str(archive),
                "--sha256", h, "--reason", "test", "--chat-external-host", "--skip-nginx-test"])
        def run(cmd, **kw):
            value = "inactive" if "is-active" in cmd else "123" if "show" in cmd else ""
            return subprocess.CompletedProcess(cmd, 0, value, "")
        self.commands = self.enterContext(patch.object(mod, "run_cmd", side_effect=run))
        self.ready = self.enterContext(patch.object(mod, "wait_for_readiness"))
        return paths, args, old

    @unittest.skipUnless(os.name == "posix", "Release Preview runs on Linux")
    def test_existing_external_basic_upgrade_and_rollback_leave_host_and_users_alone(self):
        paths, args, _ = self.external_fixture()
        mod.cmd_upgrade(paths, args)  # Complete the historical 4.18 -> 4.20 transition first.
        prior = bundle.read_json(paths.deployment_json)
        prior["chatExternalHost"]["publicAcceptance"] = "passed"
        bundle.write_json(paths.deployment_json, prior)
        prior["chatExternalHost"]["llm"] = {"candidateCount": 256, "aliasCount": 1}
        prior["chatExternalHost"]["sourcesByWorkerIdSha256"] = {"a" * 64: "test"}
        prior["acceptance"] = {"observedAt": "old"}
        bundle.write_json(paths.deployment_json, prior)
        previous = paths.current_link.resolve()
        config = {p: p.read_bytes() for p in mod.external_files(paths)[4:6]}
        args.zip = self.root / "next.zip"
        args.tag = "v4.21.0"
        args.sha256 = _make_runtime_zip(args.zip, "4.21.0")
        self.commands.reset_mock()
        with patch.object(mod, "retire_sms_permission") as retire, patch.object(mod, "detach_chat") as detach:
            args.dry_run = True
            env = next(iter(config))
            env.write_text("invalid")
            with self.assertRaisesRegex(ValueError, "Unverified"):
                mod.cmd_upgrade(paths, args)
            env.write_bytes(config[env])
            self.assertFalse(mod.cmd_upgrade(paths, args)["detachLocalServices"])
            args.dry_run = False
            result = mod.cmd_upgrade(paths, args)
            detach.assert_not_called()
            retire.assert_not_called()
        self.assertFalse(any(c.args[0][0] in ("docker", "ssh") for c in self.commands.call_args_list))
        for path, data in config.items():
            self.assertEqual(path.read_bytes(), data)
        pending = bundle.read_json(paths.deployment_json)["chatExternalHost"]
        self.assertEqual((pending["authenticationMode"], pending["publicAcceptance"]), ("basic", "pending"))
        self.assertEqual(pending["llm"], prior["chatExternalHost"]["llm"])
        self.assertEqual(pending["sourcesByWorkerIdSha256"], prior["chatExternalHost"]["sourcesByWorkerIdSha256"])
        self.assertNotIn("acceptance", bundle.read_json(paths.deployment_json))
        with self.assertRaisesRegex(ValueError, "pending"):
            mod.cmd_upgrade(paths, args)
        args.backup_dir = Path(result["backupDirectory"])
        args.keep_tag = args.tag
        with self.assertRaisesRegex(ValueError, "accepted activation"):
            mod.cmd_cleanup(paths, args)
        mod.cmd_rollback(paths, args)
        self.assertEqual(paths.current_link.resolve(), previous)
        self.assertEqual(bundle.read_json(paths.deployment_json)["chatExternalHost"], prior["chatExternalHost"])

    @unittest.skipUnless(os.name == "posix", "Release Preview runs on Linux")
    def test_external_handoff_from_activation_through_accept_and_cleanup(self):
        paths, args, _ = self.external_fixture()
        result = mod.cmd_upgrade(paths, args)
        backup = Path(result["backupDirectory"])
        deployment = bundle.read_json(paths.deployment_json)
        verification = self.root / "report.json"
        target = dict(version="4.20.0", commit="a"*40, activatedAt=deployment["activation"]["activatedAt"],
                      runtimePid="123", archiveSha256=args.sha256, recoveryPoint=backup.name)
        good = dict(verifiedAt=mod.utc_now(), target=target, passed=True, failures=[],
                    nginx={"ok": True}, llm={"passed": True})
        accept = mod.build_parser().parse_args(["accept", "--commit", target["commit"], "--tag", args.tag,
                 "--backup-dir", str(backup), "--verify-report", str(verification), "--canary-run-id", "456",
                 "--verified-workers", "206", "--business-verified"])
        with redirect_stdout(io.StringIO()) as out:
            self.assertTrue(mod.cmd_preflight(paths)["canRollback"])
            self.assertNotIn("SPRING_APPLICATION_JSON", out.getvalue())
            for change in (dict(passed=False), dict(target=dict(target, commit="b"*40)),
                           dict(verifiedAt="2001-01-01T00:00:00Z"), dict(llm={"passed": False}),
                           dict(target=dict(target, recoveryPoint="foreign"))):
                bundle.write_json(verification, dict(good, **change))
                with self.assertRaises(ValueError):
                    mod.cmd_accept(paths, accept)
            self.assertEqual(deployment, bundle.read_json(paths.deployment_json))
            bundle.write_json(verification, good)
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
            self.assertTrue(backup.exists())
            args.keep_tag = args.tag
            args.backup_dir = backup
            mod.cmd_cleanup(paths, args)
            self.assertTrue(mod.cmd_preflight(paths)["canUpgrade"])

    @unittest.skipUnless(os.name == "posix", "Release Preview runs on Linux")
    def test_legacy_basic_messages_migration_checked_activation_and_restore(self):
        paths, args, _ = self.external_fixture()
        mod.cmd_upgrade(paths, args)
        previous = paths.current_link.resolve()
        prior = bundle.read_json(paths.deployment_json)
        env = mod.external_files(paths)[4]
        old = json.loads(env.read_text().split("=", 1)[1].strip().strip("'"))
        prior["chatExternalHost"]["publicAcceptance"] = "passed"
        mass = old["xa"]["mass"]
        mass["users"] = bundle.RUNTIME_OVERRIDES["xa"]["mass"]["users"]
        mass["scenarios"] = {"llm": {"enabled": True, "default-model": "a",
                                      "models": [{"id": "a", "refill-count": 1}]}}
        mass["kernel-pacer"] = {"execution-lease-by-group": {"chat-workers": "60s"}}
        original = "SPRING_APPLICATION_JSON='" + json.dumps(old) + "'\n"
        env.write_text(original)
        bundle.write_json(paths.deployment_json, prior)
        args.tag = "v4.22.0"
        args.zip = self.root / "next.zip"
        args.sha256 = _make_runtime_zip(args.zip, "4.22.0")
        args.llm_config = self.root / "models.json"
        args.dry_run = True
        config = {"candidateCount": 32, "models": [{"id": "a"}, {"id": "b/c", "allowed-user-ids": ["1000"], "coding-only": True}],
                  "defaultModel": "a", "executionLeaseSeconds": 60}
        bundle.write_json(args.llm_config, config)
        with self.assertRaisesRegex(ValueError, "Unverified"):
            mod.cmd_upgrade(paths, args)
        prior["configurationSha256"][str(env)] = mod.sha256_file(env)
        bundle.write_json(paths.deployment_json, prior)
        for invalid in (dict(defaultModel="absent"), dict(models=config["models"] * 2),
                        dict(executionLeaseSeconds=0), dict(other=True),
                        dict(models=[{"id": "a", "refill-count": True}]),
                        dict(candidateCount=0), dict(models=[{"id": "a", "coding-only": "no"}]),
                        dict(models=[{"id": "a", "allowed-user-ids": ["bad"]}]), dict(models=[{"id": "a/../b"}])):
            bundle.write_json(args.llm_config, dict(config, **invalid))
            with self.assertRaises(ValueError):
                mod.cmd_upgrade(paths, args)
        bundle.write_json(args.llm_config, config)
        plan = mod.cmd_upgrade(paths, args)
        self.assertFalse(plan["detachLocalServices"])
        self.assertEqual(plan["llm"]["modelCount"], 2)
        self.assertEqual(env.read_text(), original)
        args.dry_run = False
        result = mod.cmd_upgrade(paths, args)
        active = json.loads(env.read_text().split("=", 1)[1].strip().strip("'"))["xa"]["mass"]
        self.assertEqual(active["scenarios"]["llm"]["models"], config["models"])
        self.assertEqual(active["kernel-pacer"]["execution-lease-by-group"], {"chat-workers": "60s"})
        self.assertEqual(json.loads(active["users"]["role-permission-grants-json"]), {"admin": ["chat.use"]})
        self.assertTrue(active["worker-assembly"]["target-pools"]["pools"]["chat-model-target"]["dimensions"][0]["multi-value"])
        self.assertEqual(bundle.read_json(paths.deployment_json)["chatExternalHost"]["llm"], plan["llm"])
        args.backup_dir = Path(result["backupDirectory"])
        mod.cmd_rollback(paths, args)
        self.assertEqual(env.read_text(), original)
        self.assertEqual(paths.current_link.resolve(), previous)
        self.assertEqual(bundle.read_json(paths.deployment_json), prior)

    @unittest.skipUnless(os.name == "posix", "Release Preview runs on Linux")
    def test_shared_inventory_cutover_preserves_effective_access(self):
        paths, args, _ = self.external_fixture()
        mod.cmd_upgrade(paths, args)
        prior = bundle.read_json(paths.deployment_json)
        env = mod.external_files(paths)[4]
        prior["chatExternalHost"]["publicAcceptance"] = "passed"
        declaration = json.loads(json.dumps(bundle.RUNTIME_OVERRIDES))
        mass = declaration["xa"]["mass"]
        mass["kernel-pacer"] = {"execution-lease-by-group": {"chat-workers": "60s"}}
        mass["users"]["role-permission-grants-json"] = '{"admin":["chat.use"],"operator":["chat.use"]}'
        mass["scenarios"]["llm"]["models"].append(
            {"id": "code", "allowed-user-ids": ["1000"], "coding-only": True})
        original = "SPRING_APPLICATION_JSON='" + json.dumps(declaration) + "'\n"
        env.write_text(original)
        prior["configurationSha256"][str(env)] = mod.sha256_file(env)
        bundle.write_json(paths.deployment_json, prior)
        args.tag = "v4.24.0"
        args.zip = self.root / "next.zip"
        args.sha256 = _make_runtime_zip(args.zip, "4.24.0")
        args.llm_config = self.root / "cutover.json"
        config = dict(channelId="project-rpc-llm-staging", candidateCount=256, providerAffinity=True)
        for invalid in (dict(candidateCount=True), dict(candidateCount=1001), dict(channelId="foreign"),
                        dict(channelId="project-rpc-llm-inference"), dict(models=[]), dict(providerAffinity="true")):
            bundle.write_json(args.llm_config, dict(config, **invalid))
            with self.assertRaises(ValueError):
                mod.llm_overlay(paths, prior, args.llm_config)
        bundle.write_json(args.llm_config, config)
        args.dry_run = True
        self.assertEqual(mod.cmd_upgrade(paths, args)["llm"]["candidateCount"], 256)
        self.assertEqual(env.read_text(), original)
        args.dry_run = False
        result = mod.cmd_upgrade(paths, args)
        updated = json.loads(env.read_text().split("=", 1)[1].strip().strip("'"))["xa"]["mass"]
        self.assertEqual(updated["users"], mass["users"])
        self.assertEqual(updated["scenarios"]["llm"], dict(mass["scenarios"]["llm"],
                         **{"candidate-count": 256, "channel-id": config["channelId"]}))
        dimensions = updated["worker-assembly"]["target-pools"]["pools"]["chat-model-target"]["dimensions"]
        self.assertEqual([d["property-key"] for d in dimensions], ["chat.models", "llm.hostKey", "llm.providerId"])
        installed = bundle.read_json(paths.deployment_json)
        rows = [{"id": m["id"], "aliases": []} for m in updated["scenarios"]["llm"]["models"]]
        for bad in ([rows[0]["id"]], ["duplicate", "duplicate"], ["a/../b"], "*"):
            rows[-1]["aliases"] = bad
            bundle.write_json(args.llm_config, dict(models=rows))
            with self.assertRaises(ValueError):
                mod.llm_overlay(paths, installed, args.llm_config)
        rows[-1]["aliases"] = ["claude-sonnet-5"]
        bundle.write_json(args.llm_config, dict(models=rows))
        text, summary = mod.llm_overlay(paths, installed, args.llm_config)
        self.assertEqual(summary["aliasCount"], 1)
        updated["scenarios"]["llm"]["models"][-1]["aliases"] = ["claude-sonnet-5"]
        self.assertEqual(json.loads(text.split("=", 1)[1].strip().strip("'"))["xa"]["mass"], updated)
        args.backup_dir = Path(result["backupDirectory"])
        mod.cmd_rollback(paths, args)
        self.assertEqual(env.read_text(), original)
        self.assertEqual(bundle.read_json(paths.deployment_json), prior)

    @unittest.skipUnless(os.name == "posix", "Release Preview runs on Linux")
    def test_external_dry_run_guards_and_restore_after_activation(self):
        paths, args, old = self.external_fixture()
        args.dry_run = True
        self.assertTrue(mod.cmd_upgrade(paths, args)["detachLocalServices"])
        self.commands.assert_not_called()
        self.assertEqual(paths.current_link.resolve(), old)
        self.assertFalse(paths.backup_parent.exists())
        args.dry_run = False
        result = mod.cmd_upgrade(paths, args)
        self.assertFalse(any(c.args[0][0] in ("docker", "ssh") for c in self.commands.call_args_list))
        self.assertIn(["systemctl", "stop", *mod.LOCAL_CHAT], [c.args[0] for c in self.commands.call_args_list])
        env, external, *legacy = mod.external_files(paths)[4:]
        self.assertTrue(all(not f.exists() for f in legacy))
        self.assertNotIn("Wants=", external.read_text())
        self.assertIn("chat-model-target", env.read_text())
        self.assertNotIn("worker-provider", env.read_text())
        self.assertNotIn("chatReference", bundle.read_json(paths.deployment_json))
        args.backup_dir = Path(result["backupDirectory"])
        args.keep_tag = args.tag
        with self.assertRaisesRegex(ValueError, "accepted activation"):
            mod.cmd_cleanup(paths, args)
        mod.cmd_rollback(paths, args)
        self.assertEqual(old, paths.current_link.resolve())
        self.assertTrue(all(f.is_file() for f in legacy))
        self.assertFalse(env.exists())
        self.assertFalse(external.exists())
        self.assertIn("chatReference", bundle.read_json(paths.deployment_json))
        self.assertEqual("old\n", paths.nginx_conf.read_text())
        with self.assertRaises(ValueError):
            mod.cmd_rollback(paths, args)

    @unittest.skipUnless(os.name == "posix", "Release Preview runs on Linux")
    def test_external_failed_readiness_restores_co_located_runtime(self):
        paths, args, old = self.external_fixture()
        self.ready.side_effect = [RuntimeError("not ready"), None]
        with self.assertRaisesRegex(RuntimeError, "not ready"):
            mod.cmd_upgrade(paths, args)
        self.assertEqual(old, paths.current_link.resolve())
        self.assertEqual(self.ready.call_count, 2)
        self.assertTrue(all(f.is_file() for f in mod.external_files(paths)[6:]))
        self.assertEqual("exec java -jar /old.jar\n", paths.start_runtime.read_text())
        self.assertIn("previous Runtime and configuration restored", paths.operations_log.read_text())

    @unittest.skipUnless(os.name == "posix", "Release Preview runs on Linux")
    def test_external_checks_origin_and_removes_only_previous_installation(self):
        paths, args, old = self.external_fixture()
        ingress = paths.ingress_deployment_json.read_bytes()
        bundle.write_json(paths.ingress_deployment_json, {"worker_groups": [], "provider_group": "chat-workers"})
        with self.assertRaisesRegex(ValueError, "Basic Chat Group"):
            mod.cmd_upgrade(paths, args)
        self.commands.assert_not_called()
        paths.ingress_deployment_json.write_bytes(ingress)
        unrelated = paths.releases_dir / "v4.17.0"
        unrelated.mkdir()
        args.backup_dir = Path(mod.cmd_upgrade(paths, args)["backupDirectory"])
        args.keep_tag = args.tag
        prior = bundle.read_json(paths.deployment_json)
        self.assertFalse(mod.external_plan(paths, prior))
        prior["chatExternalHost"]["publicAcceptance"] = "passed"
        bundle.write_json(paths.deployment_json, prior)
        mod.cmd_cleanup(paths, args)
        self.assertFalse(old.exists())
        self.assertFalse(args.backup_dir.exists())
        self.assertTrue(unrelated.exists() and paths.current_link.is_dir())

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
