"""Offline operation cut points. The package proof exercises real services separately."""

from contextlib import ExitStack
import json
import os
from pathlib import Path
from types import SimpleNamespace
import sys
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[5]
sys.path[:0] = [str(ROOT / p) for p in ("distribution/server", "xa-llm/deployment", "xa-llm/acceptance",
                                       "scenarios/batch-checks-jvm/deployment")]
from deployment import database
from deployment.common import Problem, atomic, read_json
from deployment import pipeline as flow
from xa_llm_probe import inventory, history, select_calls, confirm_calls
from deployment.common import digest


@unittest.skipUnless(sys.platform == "linux", "requires POSIX file modes")
class MasterCredentialTest(unittest.TestCase):
    def test_external_login_needs_matching_console_and_private_credential(self):
        from deployment.config import configure_login

        mass, credentials = {}, {}
        self.assertEqual(configure_login({}, mass, credentials), [])
        self.assertEqual((mass, credentials), ({}, {}))
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "secret"
            origin = "https://example.test"
            auth = {"public-origin": origin,
                    "google": {"enabled": True, "client-id": "client", "client-secret-file": str(path)},
                    "github": {"enabled": False}}
            raw = {"authentication": auth}
            for settings in ({}, {"ingress": {"portal-origin": origin + ":444"}}):
                with self.assertRaises(Problem):
                    configure_login(raw, settings, credentials)
            mass["ingress"] = {"portal-origin": origin}
            with self.assertRaises(Problem):
                configure_login(raw, mass, credentials)
            path.write_text("private-value")
            path.chmod(0o600)
            self.assertEqual(configure_login(raw, mass, credentials), ["google"])
            self.assertEqual(credentials, {"login-google": path})
            self.assertEqual(mass["authentication"], {"public-origin": origin,
                             "google": {"client-id": "client", "enabled": True}})
            self.assertNotIn("private-value", str(mass))


    def test_launcher_keeps_database_username_independent_of_login_provider_files(self):
        from deployment.host import Services, serve

        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "redis").write_text("redis://127.0.0.1:6379")
            for providers in ((), ("google",), ("github", "google")):
                credentials = {"postgres": root / "postgres", "redis": root / "redis"}
                for provider in providers:
                    credentials["login-" + provider] = root / ("login-" + provider)
                    credentials["login-" + provider].write_text("synthetic-client-secret")
                cfg = SimpleNamespace(
                    service="test", etc=root, port=1234, adapter=5678, scope="test_launch", id="test",
                    user="test", nofile=1024, memory=None, release=root, initial_heap=0, max_heap=0,
                    credentials=credentials, login_providers=list(providers), pg={"runtime": {"XA_MASS_DATABASE_USERNAME": "runtime_owner"}},
                    db={"url": "jdbc:postgresql://localhost/test"}, identity={"jar": "test.jar"},
                    runtime=root / "runtime.yaml", settings=b"{}", tls=False,
                )
                services = Services(cfg)
                services.launch.write_bytes(services.units[services.launch])
                with patch.dict(os.environ, CREDENTIALS_DIRECTORY=directory), patch("os.execve") as execute:
                    serve(services.launch)
                _, command, env = execute.call_args.args
                self.assertEqual(env["XA_MASS_DATABASE_USERNAME"], "runtime_owner")
                actual = [flag for flag in command if flag.startswith("--xa.mass.authentication.")]
                self.assertEqual(actual, [f"--xa.mass.authentication.{p}.client-secret-file={root / ('login-' + p)}"
                                          for p in providers])
                self.assertNotIn("synthetic-client-secret", str((services.units, command, env)))

    def test_owner_only_view_of_systemd_credential(self):
        from deployment.host import private_master

        with tempfile.TemporaryDirectory() as temp:
            credentials = Path(temp)
            source = credentials / "master"
            source.write_bytes(os.urandom(32))
            source.chmod(0o400)
            self.assertEqual(private_master(credentials), source)
            runtime = credentials / "private"
            runtime.mkdir(mode=0o700)
            with patch.dict(os.environ, RUNTIME_DIRECTORY=str(runtime)):
                source.chmod(0o444)
                with self.assertRaises(PermissionError):
                    private_master(credentials)
                source.chmod(0o440)
                runtime.chmod(0o750)
                with self.assertRaises(PermissionError):
                    private_master(credentials)
                runtime.chmod(0o700)
                view = private_master(credentials)
                self.assertEqual(view.stat().st_mode & 0o777, 0o400)
                self.assertEqual(source.stat().st_mode & 0o777, 0o440)
                self.assertTrue(view.read_bytes() == source.read_bytes())
                with self.assertRaises(FileExistsError):
                    private_master(credentials)


class MemberUpgradeTest(unittest.TestCase):
    def test_target_grants_reject_role_fan_out_and_malformed_member_grants(self):
        from deployment.config import user_grants
        role, member = "role-permission-grants-json", "member-permission-grants-json"
        user_grants({"users": {role: '{"admin":["chat.use"]}', member: '{"ops01":["runtime.view"]}'}})
        for field, bad in (
            (role, '{"operator":["runtime.view"]}'), (role, '{"member":["runtime.view"]}'),
            (member, '{"ops01":["users.manage"]}'), (member, '{"ops01":["chat.use"]}'),
            (member, '{"ops01":["runtime.view","runtime.view"]}'), (member, '{"ops01":[]}'),
            (member, '{"ops01":["runtime.view"],"ops01":["batch-checks.configuration"]}'),
            (member, '{"*":["runtime.view"]}'), (member, "null"), (member, {"ops01": ["runtime.view"]}),
        ):
            with self.subTest(field=field, value=bad), self.assertRaises(Problem):
                user_grants({"users": {field: bad}})

    def test_preflight_uses_the_live_settings_and_only_shows_account_evidence(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(database, "secret", return_value="private"):
            runtime = Path(tmp) / "runtime.yaml"
            old = '{"operator":["runtime.view"]}'
            new = '{"ops01":["runtime.view"]}'
            runtime.write_text(json.dumps({"xa": {"mass": {"users": {"role-permission-grants-json": old}}}}))
            cfg = SimpleNamespace(runtime=runtime, contract=10, env=dict, jar="server", redis=None,
                settings=json.dumps({"xa": {"mass": {
                    "scenarios": {"llm": {"enabled": True, "member-creation-enabled": True}},
                    "users": {"member-permission-grants-json": new}}}}))
            report = dict(user="ops02", requiredMemberGrants=["runtime.view"])
            summary = dict(accountTotals=dict(restrictedAccess=1), conflicts=1)
            output = "\n".join([json.dumps(dict(report, to="SPLIT", unrelated="private")), json.dumps(summary)])
            with patch.object(database, "execute", return_value=SimpleNamespace(
                    stdout=output.encode(), returncode=1)) as run:
                with self.assertRaisesRegex(Problem, "ACCOUNT_CONFLICT") as blocked:
                    database.command(cfg, "plan-accounts")
                self.assertEqual(blocked.exception.fields["actual"]["accounts"], [report])
                self.assertNotIn("private", str(blocked.exception.fields))
                run.return_value = SimpleNamespace(stdout=b"", returncode=0)
                database.command(cfg, "migrate")
                for call in run.call_args_list:
                    self.assertEqual(call.kwargs["env"]["XA_MASS_PREVIOUS_ROLE_GRANTS"], old)
                    self.assertEqual(call.kwargs["env"]["XA_MASS_TARGET_MEMBER_GRANTS"], new)
                    self.assertEqual(call.kwargs["env"]["XA_MASS_TARGET_MEMBER_CREATION_ENABLED"], "true")
                runtime.unlink()
                with self.assertRaisesRegex(Problem, "MEMBER_SOURCE_UNKNOWN"):
                    database.command(cfg, "plan-accounts")
                self.assertEqual(run.call_count, 2)
                for action in ("init", "verify", "compatible", "plan-accounts"):
                    args = ["initial.json"] if action == "plan-accounts" else []
                    database.command(cfg, action, *args)
                    env = run.call_args.kwargs["env"]
                    self.assertEqual(env["XA_MASS_TARGET_MEMBER_GRANTS"], new)
                    self.assertEqual(env["XA_MASS_TARGET_MEMBER_CREATION_ENABLED"], "true")
                    self.assertNotIn("XA_MASS_PREVIOUS_ROLE_GRANTS", env)
                self.assertNotIn("XA_MASS_REDIS_URL", env)
                run.return_value = SimpleNamespace(stdout=b'{"accountTotals":{},"conflicts":0}', returncode=0)
                database.command(cfg, "plan-accounts", current_accounts=True)
                env = run.call_args.kwargs["env"]
                self.assertEqual(env["XA_MASS_TARGET_MEMBER_GRANTS"], new)
                self.assertNotIn("XA_MASS_PREVIOUS_ROLE_GRANTS", env)
                self.assertNotIn("XA_MASS_REDIS_URL", env)
                run.return_value = SimpleNamespace(stdout=b"", returncode=1)
                with self.assertRaisesRegex(Problem, "INITIAL_ACCOUNT_PREFLIGHT"):
                    database.command(cfg, "plan-accounts", "initial.json")
                run.return_value = SimpleNamespace(stdout=b"", returncode=0)
                for llm in ({}, {"enabled": False, "member-creation-enabled": True},
                            {"enabled": True, "member-creation-enabled": False}):
                    cfg.settings = json.dumps({"xa": {"mass": {"scenarios": {"llm": llm}}}})
                    database.command(cfg, "verify")
                    self.assertEqual(run.call_args.kwargs["env"]["XA_MASS_TARGET_MEMBER_CREATION_ENABLED"], "false")


class SchemaTest(unittest.TestCase):
    def test_previous_groups_are_taken_only_from_installed_runtime(self):
        import json
        with tempfile.TemporaryDirectory() as tmp:
            runtime = Path(tmp) / "runtime.yaml"
            def read(groups):
                runtime.write_text(json.dumps({"xa": {"mass": {"worker-provider": groups}}}))
                return database.previous_provider_groups(runtime)
            self.assertEqual(read({"group-id": "old"}), ["old"])
            self.assertEqual(read({"group-ids": ["two", "one"]}), ["one", "two"])
            self.assertEqual(read({}), [])
            with self.assertRaises(Problem):
                read({"group-id": "old", "group-ids": ["new"]})
            runtime.unlink()
            with self.assertRaises(Problem):
                database.previous_provider_groups(runtime)

    def test_unconfirmed_suffix_is_only_valid_against_the_stopped_backup(self):
        import json
        from contextlib import nullcontext
        from deployment import database as pg

        history = [[4, "4", "SQL", "V4__runtime.sql", 1, True]]
        prior = dict(version=170012, ready=True, deployment="preview", scope="test_preview",
                     minimumRuntimeContract=1, running=False, history=history, migration=4, validatedRank=4)
        current = dict(prior, history=history + [[5, "5", "SQL", "V5__groups.sql", 2, True]], migration=5)
        with patch.object(pg.db, "native", return_value=nullcontext({})), \
             patch.object(pg.db, "identity", return_value=dict(deployment="preview",scope="test_preview")), \
             patch.object(pg.db, "query", side_effect=lambda *args: json.dumps(current)):
            with self.assertRaises(ValueError):
                pg.db.check()
            for invalid in (dict(prior, scope="test_other"), dict(prior, history=[]),
                            dict(prior, running=True), dict(prior, validatedRank=3)):
                with self.assertRaises(ValueError):
                    pg.db.check(migrating_from=invalid)
            self.assertEqual(pg.db.check(migrating_from=prior), current)
            current["minimumRuntimeContract"] = 2
            with self.assertRaises(ValueError):
                pg.db.check(migrating_from=prior)
            current.update(migration=7, history=history + [[7, "7", "SQL", "V7__group_channel_pricing.sql", 7, True]])
            self.assertEqual(pg.db.check(migrating_from=prior), current)
            current["minimumRuntimeContract"] = 3
            with self.assertRaises(ValueError):
                pg.db.check(migrating_from=prior)
            version7 = dict(current, minimumRuntimeContract=2, validatedRank=7)
            current.update(migration=8, history=current["history"] + [[8, "8", "SQL", "V8__customer_agents.sql", 8, True]])
            self.assertEqual(pg.db.check(migrating_from=prior), current)
            current["validatedRank"] = 7
            self.assertEqual(pg.db.check(migrating_from=version7), current)
            current["minimumRuntimeContract"] = 4
            with self.assertRaises(ValueError):
                pg.db.check(migrating_from=version7)
            current.update(migration=10, history=current["history"] + [
                [9, "9", "SQL", "V9__usage_user_day.sql", 9, True],
                [10, "10", "SQL", "V10__account_permissions.sql", 10, True]])
            self.assertEqual(pg.db.check(migrating_from=version7), current)
            current["history"][-1][3] = "V10__unreviewed.sql"
            with self.assertRaises(ValueError):
                pg.db.check(migrating_from=version7)
            current.update(migration=7, history=version7["history"], validatedRank=prior["validatedRank"])
            current["minimumRuntimeContract"] = 2
            current["running"] = True
            with self.assertRaises(ValueError):
                pg.db.check(migrating_from=prior)

    def test_only_the_committed_member_migration_explains_a_contract_ten_retry(self):
        from contextlib import nullcontext
        history = [[15, "15", "SQL", "V15__invitation_enrollment.sql", 15, True]]
        saved = dict(version=170012, ready=True, deployment="preview", scope="test_preview",
                     minimumRuntimeContract=8, running=False, history=history, migration=15, validatedRank=15)
        video = [16, "16", "SQL", "V16__seedance_video_tasks.sql", 16, True]
        member = [17, "17", "SQL", "V17__unified_project_member.sql", 17, True]
        current = dict(saved, history=history + [video, member], migration=17, minimumRuntimeContract=10)
        with patch.object(database.db, "native", return_value=nullcontext({})), \
             patch.object(database.db, "identity", return_value=dict(deployment="preview", scope="test_preview")), \
             patch.object(database.db, "query", side_effect=lambda *args: json.dumps(current)):
            self.assertEqual(database.db.check(migrating_from=saved), current)
            installed = dict(saved, history=history + [video], migration=16, validatedRank=16, minimumRuntimeContract=9)
            current["validatedRank"] = 16
            self.assertEqual(database.db.check(migrating_from=installed), current)
            member_snapshot = dict(current, validatedRank=17)
            current.update(history=current["history"]+[[18, "18", "SQL", "V18__wallet_reconciliation.sql", 18, True]],
                           validatedRank=17, migration=18, minimumRuntimeContract=11)
            self.assertEqual(database.db.check(migrating_from=member_snapshot), current)
            wallet_snapshot = dict(current, validatedRank=18)
            current.update(history=current["history"]+[[19, "19", "SQL", "V19__llm_usage_evidence.sql", 19, True]],
                           validatedRank=18, migration=19, minimumRuntimeContract=12)
            self.assertEqual(database.db.check(migrating_from=wallet_snapshot), current)
            evidence = dict(current, validatedRank=19)
            current.update(history=evidence["history"]+[[20, "20", "SQL", "V20__platform_service_points.sql", 20, True]],
                           validatedRank=19, migration=20, minimumRuntimeContract=13)
            self.assertEqual(database.db.check(migrating_from=evidence), current)
            points_snapshot = dict(current, validatedRank=20)
            current.update(history=points_snapshot["history"]+[[21, "21", "SQL", "V21__video_settlement.sql", 21, True]],
                           validatedRank=20, migration=21, minimumRuntimeContract=14)
            self.assertEqual(database.db.check(migrating_from=points_snapshot), current)
            video = dict(current, validatedRank=21)
            profiles = dict(video,history=video["history"]+[[22, "22", "SQL", "V22__llm_model_profiles.sql", 22, True]],
                            migration=22, minimumRuntimeContract=15)
            current.update(profiles)
            self.assertEqual(database.db.check(migrating_from=video), current)
            saved = dict(current, validatedRank=22)
            current.update(history=saved["history"]+[[23, "23", "SQL", "V23__unify_model_access.sql", 23, True]],
                           validatedRank=22, migration=23, minimumRuntimeContract=16)
            self.assertEqual(database.db.check(migrating_from=saved), current)
            unified = dict(current, validatedRank=23)
            current.update(history=unified["history"]+[[24, "24", "SQL", "V24__llm_responses.sql", 24, True]],
                           validatedRank=23, migration=24, minimumRuntimeContract=17)
            self.assertEqual(database.db.check(migrating_from=unified), current)
            responses = dict(current, validatedRank=24)
            current.update(history=responses["history"]+[[25, "25", "SQL", "V25__llm_channel_protocols.sql", 25, True]],
                           validatedRank=24, migration=25, minimumRuntimeContract=18)
            self.assertEqual(database.db.check(migrating_from=responses), current)
            current["history"][-1][3] = "V25__unreviewed.sql"
            with self.assertRaises(ValueError):
                database.db.check(migrating_from=responses)
            current.update(responses, validatedRank=23)
            current["history"][-1][3] = "V24__unreviewed.sql"
            with self.assertRaises(ValueError):
                database.db.check(migrating_from=unified)
            current.update(unified, validatedRank=22)
            current["history"][-1][3] = "V23__unreviewed.sql"
            with self.assertRaises(ValueError):
                database.db.check(migrating_from=saved)
            current.update(saved, validatedRank=21)
            current["history"][-1][3] = "V22__unreviewed.sql"
            with self.assertRaises(ValueError):
                database.db.check(migrating_from=video)
            current.update(video, validatedRank=20)
            current["history"][-1][3] = "V21__unreviewed.sql"
            with self.assertRaises(ValueError):
                database.db.check(migrating_from=points_snapshot)
            current.update(points_snapshot, validatedRank=19)
            current["history"][-1][3] = "V20__unreviewed.sql"
            with self.assertRaises(ValueError):
                database.db.check(migrating_from=evidence)
            current.update(evidence, validatedRank=18)
            current["history"][-1][3] = "V19__unreviewed.sql"
            with self.assertRaises(ValueError):
                database.db.check(migrating_from=wallet_snapshot)
            current.update(wallet_snapshot, validatedRank=17)
            current["history"][-1][3] = "V18__unreviewed.sql"
            with self.assertRaises(ValueError):
                database.db.check(migrating_from=member_snapshot)
            current.update(member_snapshot, validatedRank=16)
            current["history"][-1][3] = "V17__unreviewed.sql"
            with self.assertRaises(ValueError):
                database.db.check(migrating_from=installed)

    def test_confirmed_prefix_and_minimum(self):
        versions = {f"V{i}__migration.sql": i for i in range(1, 4)}
        rows = [[n, str(n), "SQL", name, n, True] for name, n in versions.items()]

        def probe(history, contract=1):
            return database.compare(dict(history=history, minimumRuntimeContract=contract), versions, 1)

        self.assertEqual(probe(rows), "verify")
        self.assertEqual(probe(rows[:2]), "migrate")
        self.assertEqual(probe(rows + [[4, "4", "SQL", "V4__other.sql", 4, True]]), "compatible")
        for history in (rows[1:], rows[::-1], rows[:2] + [[3, "3", "SQL", rows[2][3], -1, True]]):
            with self.assertRaisesRegex(Problem, "SCHEMA_DRIFT"):
                probe(history)
        with self.assertRaisesRegex(Problem, "INCOMPATIBLE_RUNTIME"):
            probe(rows, 2)


@unittest.skipUnless(sys.platform == "linux", "needs POSIX symlinks and directory fsync")
class InterruptedDeployment(unittest.TestCase):
    def fixture(self, stack):
        root = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        home = root / "installed"
        cfg = SimpleNamespace(
            id="demo",
            input_path=root / "deployment.yaml",
            home=home,
            root=root / "package",
            etc=root / "etc",
            evidence=root / "proof",
            binding={"deployment": "demo"},
            identity={"tag": "v1.2.3", "jar": "server.jar"},
            release=home / "releases/v1.2.3",
            current=home / "current",
            jar="server.jar",
            scope="test_demo",
            state=root / "deployment.json",
            op=root / "operation.json",
            receipt=root / "release.json",
            runtime_id="r1",
            reference=None,
            audit=root / "operations.log",
            tls=True,
            port=4567,
            contract=1,
            apps={"batch-checks": False}, login_providers=[],
            restart_proof=False,
            inventory=None,
        )
        seed = root / "seed"
        atomic(seed, b"admin")
        cfg.admin = seed
        cfg.bootstrap = {"administrator-seed": str(seed)}
        cfg.root.mkdir()
        flags = dict(db=False, live=False, open=False, web=False)
        calls = []

        class Host:
            name, web, unit, webunit, nginx_id, gate, units, listener = (
                "runtime",
                "web",
                "runtime",
                "web",
                "n1",
                root / "gate",
                {},
                None,
            )

            def __init__(self, c):
                self.cfg = c

            def request(self, path, **kwargs):
                if path == "/api/v1/me" and "headers" in kwargs:
                    return flags.get("me", (200, '{"role":{"permissions":["platform.manage"]}}'))
                if path != "/api/v1/auth/providers":
                    raise AssertionError("Expected an unauthenticated login provider check")
                return flags.get("providers", (200, "[]"))

            def fingerprints(self):
                return {}

            def ports(self):
                return {"loopback": [4567], "public": []}

            def check_ports(self, *args):
                pass

            def validate_ingress(self):
                pass

            def public_status(self):
                return 200 if flags["open"] else 503

            def configure(self):
                calls.append("configure")

            def restrict(self, *args):
                self.admission(False)

            def admission(self, allowed):
                flags["open"] = allowed
                if allowed:
                    self.gate.touch()
                else:
                    self.gate.unlink(missing_ok=True)

            def activate_ingress(self, reload):
                flags["web"] = True

            def stop(self):
                raise AssertionError("Unexpected stop")

        def state(unit):
            if unit == "xa-mass-deploy.service":
                return dict(ActiveState="active" if flags.get("deploying") else "inactive")
            live = flags["live" if unit == "runtime" else "web"]
            return dict(
                ActiveState="active" if live else "inactive",
                FragmentPath=unit if live else "",
                NeedDaemonReload="no",
                MainPID=112 if live else 0,
            )

        def install(*args):
            if not cfg.release.exists():
                cfg.release.mkdir(parents=True)
                calls.append("install")

        def inspect(*_):
            if flags["db"]:
                return dict(
                    running=flags["live"],
                    history=[[1, "1", "SQL", "V1__init.sql", 42, True]],
                    minimumRuntimeContract=1,
                    validatedRank=1,
                )

        def initialize(_, action, previous_groups=None):
            if action == "init":
                self.assertFalse(flags["db"])
                flags["db"] = True
                calls.append("init")
            return inspect()

        def ctl(verb, unit):
            self.assertEqual((verb, unit), ("start", "runtime"))
            calls.append("start")
            flags["live"] = True

        def verify(svc, op, receipt, *, accept_calls=None):
            self.assertTrue(flags["live"])
            return receipt or {"callIds": ["one", "two"]}

        stack.enter_context(
            patch.multiple(
                database,
                packaged_migrations=lambda jar: {"V1__init.sql": 42},
                inspect=inspect,
                initialize=initialize,
                redis=lambda *a: None,
            )
        )
        stack.enter_context(
            patch.multiple(
                flow,
                Services=Host,
                service_state=state,
                match_runner=lambda *a: True,
                ctl=ctl,
                install=install,
                package=lambda *a: cfg.identity,
                verify=verify,
                ready=lambda p: flags["live"],
                directory=lambda p, *a: p.mkdir(exist_ok=True),
            )
        )
        return cfg, flags, calls

    def test_reference_is_pinned_before_drain_and_reused_on_resume(self):
        with ExitStack() as stack:
            cfg, flags, calls = self.fixture(stack)
            cfg.reference = cfg.etc / "models-v1.2.3.catalog"
            docs = []
            def fetch():
                docs.append("download")
                return b"test"
            source = SimpleNamespace(download=fetch, convert=lambda raw, date: dict(date=date, sha256=digest(raw)),
                                     render=lambda doc: b"validated reference")
            stack.enter_context(patch.dict(sys.modules, {"xa_llm_reference": source}))
            flow.Pipeline(cfg).run(True, True)
            self.assertFalse(docs)
            with patch.object(source,"download",side_effect=OSError("offline")), self.assertRaisesRegex(Problem, "REFERENCE_DOWNLOAD"):
                flow.Pipeline(cfg).run()
            self.assertNotIn("install", calls)
            self.assertFalse(cfg.op.exists())
            self.assertFalse(cfg.audit.exists())
            with patch.object(flow.Pipeline, "step", side_effect=InterruptedError), self.assertRaises(InterruptedError):
                flow.Pipeline(cfg).run()
            pinned = read_json(cfg.op)["modelReference"]
            self.assertEqual(pinned["sha256"],digest(cfg.reference.read_bytes()))
            self.assertEqual(flow.Pipeline(cfg).run()["status"], "completed")
            self.assertEqual(read_json(cfg.state)["modelReference"],pinned)
            self.assertEqual(flow.Pipeline(cfg).run()["code"], "NO_CHANGE")
            self.assertEqual(docs, ["download"])
            cfg.reference.write_bytes(b"changed")
            with self.assertRaisesRegex(Problem,"REFERENCE_DRIFT"):
                flow.Pipeline(cfg).run(True)

    def test_point_cutover_stops_before_drain_or_backup(self):
        with ExitStack() as stack:
            cfg, flags, calls = self.fixture(stack)
            flow.Pipeline(cfg).run()
            before = list(calls)
            stack.enter_context(patch.object(database, "packaged_migrations", return_value={
                "V1__init.sql": 42, "V12__batch_credits.sql": 12}))
            stack.enter_context(patch.object(database, "sql", return_value="1"))
            command = stack.enter_context(patch.object(database, "command",
                side_effect=Problem("POINT_CUTOVER_BLOCKED", "Pending point task.")))
            for dry in (True, False):
                with self.assertRaisesRegex(Problem, "POINT_CUTOVER_BLOCKED"):
                    flow.Pipeline(cfg).run(read_only=dry, dry_run=dry)
                command.assert_called_with(cfg, "plan-points")
                self.assertEqual(calls, before)
                self.assertTrue(flags["live"])
                self.assertFalse(cfg.op.exists())
                self.assertFalse((cfg.home / "recovery").exists())

    def test_live_account_conflict_precedes_drain_and_does_not_claim_the_deployment(self):
        with ExitStack() as stack:
            cfg, flags, calls = self.fixture(stack)
            flow.Pipeline(cfg).run()
            before = list(calls)
            stack.enter_context(patch.object(database, "packaged_migrations", return_value={
                "V1__init.sql": 42, "V10__account_permissions.sql": 9}))
            stack.enter_context(patch.object(database, "sql", return_value="1"))
            command = stack.enter_context(patch.object(database, "command",
                side_effect=Problem("ACCOUNT_CONFLICT", "Separate business access.")))
            for dry in (True, False):
                with self.assertRaisesRegex(Problem, "ACCOUNT_CONFLICT"):
                    flow.Pipeline(cfg).run(read_only=dry, dry_run=dry)
                command.assert_called_with(cfg, "plan-accounts")
                self.assertEqual(calls, before)
                self.assertTrue(flags["live"])
                self.assertFalse(cfg.op.exists())
                self.assertFalse((cfg.home / "recovery").exists())
            command.side_effect = None
            command.return_value = {"conflicts": 0, "counts": {"supplier": 1}}
            result = flow.Pipeline(cfg).run(read_only=True, dry_run=True)
            self.assertEqual(result["accountPreflight"], command.return_value)
            self.assertTrue(flags["live"])

    def test_v17_stops_incompatible_accounts_before_claim_or_drain(self):
        with ExitStack() as stack:
            cfg, flags, calls = self.fixture(stack)
            flow.Pipeline(cfg).run()
            cfg.contract = 10
            before = list(calls)
            stack.enter_context(patch.object(database, "packaged_migrations", return_value={
                "V1__init.sql": 42, "V17__unified_project_member.sql": 99}))
            stack.enter_context(patch.object(database, "sql", return_value="1"))
            command = stack.enter_context(patch.object(database, "command",
                side_effect=Problem("ACCOUNT_CONFLICT", "Review named member grants.")))
            for dry in (True, False):
                with self.assertRaisesRegex(Problem, "ACCOUNT_CONFLICT"):
                    flow.Pipeline(cfg).run(read_only=dry, dry_run=dry)
                command.assert_called_with(cfg, "plan-accounts")
                self.assertEqual(calls, before)
                self.assertTrue(flags["live"])
                self.assertFalse(cfg.op.exists())
                self.assertFalse((cfg.home / "recovery").exists())

    def test_initial_account_preflight_precedes_the_operation_fingerprint(self):
        with ExitStack() as stack:
            cfg, flags, calls = self.fixture(stack)
            cfg.contract = 10
            command = stack.enter_context(patch.object(database, "command",
                side_effect=Problem("INITIAL_ACCOUNT_PREFLIGHT", "Check the initial directory.")))
            for dry in (True, False):
                with self.assertRaisesRegex(Problem, "INITIAL_ACCOUNT_PREFLIGHT"):
                    flow.Pipeline(cfg).run(read_only=dry, dry_run=dry)
                command.assert_called_with(cfg, "plan-accounts", cfg.admin)
                self.assertFalse(cfg.op.exists())
                self.assertFalse(flags["db"])
                self.assertEqual(calls, [])
            cfg.runtime_id = "corrected"
            command.side_effect = None
            self.assertEqual(flow.Pipeline(cfg).run()["code"], "ACCEPTED")
            self.assertEqual(calls.count("init"), 1)

    def test_changed_configuration_rechecks_members_on_an_installed_v17_before_stopping(self):
        with ExitStack() as stack:
            cfg, flags, calls = self.fixture(stack)
            flow.Pipeline(cfg).run()
            before = list(calls)
            cfg.contract = 10
            current = database.inspect(cfg)
            current.update(minimumRuntimeContract=10, validatedRank=17)
            current["history"].append([17, "17", "SQL", "V17__unified_project_member.sql", 99, True])
            stack.enter_context(patch.object(database, "inspect", return_value=current))
            stack.enter_context(patch.object(database, "packaged_migrations", return_value={
                "V1__init.sql": 42, "V17__unified_project_member.sql": 99}))
            stack.enter_context(patch.object(database, "sql", return_value="1"))
            command = stack.enter_context(patch.object(database, "command",
                side_effect=Problem("ACCOUNT_CONFLICT", "Member creation requires chat.use.")))
            flow.Pipeline(cfg).run(read_only=True, dry_run=True)
            cfg.runtime_id = "enrollment-enabled"
            flow.Pipeline(cfg).run(read_only=True)
            command.assert_not_called()
            for dry in (True, False):
                with self.assertRaisesRegex(Problem, "ACCOUNT_CONFLICT"):
                    flow.Pipeline(cfg).run(read_only=dry, dry_run=dry)
                command.assert_called_with(cfg, "plan-accounts", current_accounts=True)
                self.assertEqual(calls, before)
                self.assertTrue(flags["live"])
                self.assertFalse(cfg.op.exists())
                self.assertFalse((cfg.home / "recovery").exists())

    def test_stopped_import_checks_target_members_without_a_previous_installation(self):
        with ExitStack() as stack:
            cfg, flags, calls = self.fixture(stack)
            cfg.contract = 10
            flags["db"] = True
            cfg.bootstrap = {"import-manifest": "verified", "confirmation": "accepted"}
            verify_import = stack.enter_context(patch.object(database, "takeover"))
            command = stack.enter_context(patch.object(database, "command",
                side_effect=Problem("ACCOUNT_CONFLICT", "Check the imported members.")))
            with self.assertRaisesRegex(Problem, "ACCOUNT_CONFLICT"):
                flow.Pipeline(cfg).run()
            verify_import.assert_called_once_with(cfg)
            command.assert_called_once_with(cfg, "plan-accounts", current_accounts=True)
            self.assertFalse(cfg.op.exists())
            self.assertEqual(calls, [])

    def test_interrupted_grant_conversion_reenters_migrate_with_the_original_groups(self):
        with ExitStack() as stack:
            cfg, flags, calls = self.fixture(stack)
            flow.Pipeline(cfg).run()
            flags["live"] = False
            cfg.runtime = cfg.etc / "runtime.yaml"
            atomic(cfg.runtime, {"xa": {"mass": {"worker-provider": {"group-id": "original"}}}})
            previous = database.inspect(cfg)
            pending = dict(previous, migration=2, history=previous["history"] + [[2, "2", "SQL", "V2__grant.sql", 9, True]])
            stack.enter_context(patch.object(database, "packaged_migrations", return_value={
                "V1__init.sql": 42, "V2__grant.sql": 9}))
            stack.enter_context(patch.object(database, "sql", return_value="1"))
            attempts = []

            def migrate(_, action, groups):
                attempts.append((action, groups))
                if len(attempts) == 1:
                    raise InterruptedError()
                return dict(pending, validatedRank=2)

            def recovery(p):
                point = cfg.home / "recovery" / p.op["operationId"]
                if not point.exists():
                    (point / "postgresql").mkdir(parents=True)
                    atomic(point / "postgresql/backup.json", previous)
                    calls.append("backup")
                p.op["recoveryPoint"] = str(point)

            stack.enter_context(patch.object(flow.Pipeline, "recovery", recovery))
            stack.enter_context(patch.object(database, "initialize", migrate))
            with self.assertRaises(InterruptedError):
                flow.Pipeline(cfg).run()
            self.assertEqual(read_json(cfg.op)["stage"], "Database")
            running = dict(pending, running=True, validatedRank=2)
            with patch.object(database, "inspect", side_effect=[pending, running]) as probe:
                self.assertEqual(flow.Pipeline(cfg).run()["status"], "completed")
                self.assertEqual(probe.call_args_list[0].args[1], previous)
            self.assertEqual(attempts, [("migrate", ["original"])] * 2)
            self.assertEqual(calls.count("backup"), 1)

    def test_confirmation_cannot_start_an_install(self):
        with ExitStack() as stack:
            cfg, flags, calls = self.fixture(stack)
            with self.assertRaises(Problem) as error:
                flow.Pipeline(cfg).run(accept_calls=["0" * 16])
            self.assertEqual("CALL_SELECTION", error.exception.fields["code"])
            self.assertFalse(cfg.op.exists())
            self.assertFalse(flags["live"])
            self.assertNotIn("init", calls)

    def test_each_side_effect_survives_a_fresh_invocation(self):
        for point in (
            "Drain",
            "Backup",
            "Database",
            "Install",
            "Configure",
            "Start",
            "Verify",
            "Complete",
            "opened",
        ):
            with self.subTest(point=point), ExitStack() as stack:
                cfg, flags, calls = self.fixture(stack)
                self.assertEqual(flow.Pipeline(cfg).run(True, True)["kind"], "install")
                self.assertFalse(cfg.op.exists())

                def cut(p, stage):
                    if stage == point:
                        raise InterruptedError()
                    original(p, stage)

                original = flow.Pipeline.step
                audit = flow.audit

                def finish(c, op, phase):
                    if phase == "done" and point == "opened":
                        raise InterruptedError()
                    audit(c, op, phase)

                with patch.object(flow.Pipeline, "step", cut), patch.object(flow, "audit", finish):
                    with self.assertRaises(InterruptedError):
                        flow.Pipeline(cfg).run()
                self.assertEqual(flags["open"], point == "opened")
                identity = read_json(cfg.op)["operationId"]
                result = flow.Pipeline(cfg).run()
                self.assertEqual(result["operationId"], identity)
                self.assertTrue(flags["open"])
                self.assertFalse(cfg.op.exists())
                self.assertEqual(flow.Pipeline(cfg).run()["code"], "NO_CHANGE")
                self.assertEqual(calls.count("init"), 1)
                self.assertEqual(calls.count("start"), 1)
                self.assertEqual(calls.count("install"), 1)

    def test_fresh_operator_sees_one_actual_stage_and_never_gets_a_second_call_command(self):
        with ExitStack() as stack:
            cfg, flags, calls = self.fixture(stack)
            with patch.object(flow, "verify", side_effect=InterruptedError):
                with self.assertRaises(InterruptedError):
                    flow.Pipeline(cfg).run()
            before = list(calls)
            op = read_json(cfg.op)
            op["memberJourney"] = dict(calls={"native": {"status": "sent_or_unknown"}}, cleanup="required")
            op["inputs"] = dict(
                acceptance=dict(
                    userId="smoke",
                    group="lab",
                    channel="test",
                    requests=[
                        dict(entrypoint=entry, model=entry, maximumCalls=1)
                        for entry in ("native", "playground")
                    ],
                )
            )
            op["inputSha256"] = digest(flow.canonical(op["inputs"]))
            atomic(cfg.op, op)
            flags["deploying"] = True
            with patch.object(database,"inspect",side_effect=AssertionError("No transitional PG probe")):
                active = flow.Pipeline(cfg).run(True)
            self.assertEqual(active["status"], "in_progress")
            self.assertIsNone(active["runtimePid"])
            self.assertEqual(active["code"], "DEPLOYMENT_RUNNING")
            self.assertFalse(active["ready"])
            self.assertNotIn("nextCommand", active)
            flags["deploying"] = False
            for dry in (True, False):
                resume = flow.Pipeline(cfg).run(True, dry)
                self.assertEqual(
                    ("Verify", "Verify", "RECONCILE_CALLS", False),
                    tuple(resume[k] for k in ("stage", "unfinishedStage", "code", "deployerActive")),
                )
                self.assertEqual(
                    [
                        str(cfg.root / "xa-mass"),
                        "deploy",
                        "--version",
                        "v1.2.3",
                        "--config",
                        str(cfg.input_path),
                    ],
                    resume["nextCommand"],
                )
                self.assertEqual(
                    ["sent_or_unknown", "not_sent"], [r["state"] for r in resume["acceptance"]["requests"]]
                )
            op["memberJourney"] = dict(calls={}, cleanup="pending", verified={"callIds": ["first", "second"]})
            atomic(cfg.op, op)
            self.assertEqual(flow.Pipeline(cfg).run(True)["code"], "RESUME_CLEANUP")
            op["lastResult"] = Problem("CALL_AMBIGUOUS", "Inspect the original records.").fields
            atomic(cfg.op, op)
            blocked = flow.Pipeline(cfg).run(True)
            self.assertEqual(blocked["code"], "CALL_AMBIGUOUS")
            self.assertNotIn("nextCommand", blocked)
            self.assertEqual(before, calls)
            self.assertEqual(op, read_json(cfg.op))

    def test_login_mismatch_blocks_activation_then_same_operation_can_recover(self):
        with ExitStack() as stack:
            cfg, flags, calls = self.fixture(stack)
            cfg.login_providers = ["github", "google"]
            flags["providers"] = (200, '["github"]')
            with self.assertRaisesRegex(Problem, "LOGIN_PROVIDERS_MISMATCH") as cm:
                flow.Pipeline(cfg).run()
            self.assertEqual(cm.exception.fields["status"], "pending_acceptance")
            self.assertEqual(cm.exception.fields["expected"], ["github", "google"])
            self.assertEqual(cm.exception.fields["actual"], ["github"])
            self.assertFalse(flags["open"])
            self.assertFalse(cfg.state.exists())
            op = read_json(cfg.op)["operationId"]
            flags["providers"] = (503, "private content")
            with self.assertRaisesRegex(Problem, "LOGIN_PROVIDERS_UNAVAILABLE") as cm:
                flow.Pipeline(cfg).run()
            self.assertNotIn("private content", str(cm.exception.fields))
            self.assertFalse(flags["open"])
            flags["providers"] = (200, '["google","github"]')
            self.assertEqual(flow.Pipeline(cfg).run()["operationId"], op)
            self.assertTrue(flags["open"])
            self.assertEqual(calls.count("start"), 1)

    def test_no_change_reports_login_drift_without_restricting_other_traffic(self):
        with ExitStack() as stack:
            cfg, flags, calls = self.fixture(stack)
            cfg.login_providers = ["google"]
            flags["providers"] = (200, '["google"]')
            flow.Pipeline(cfg).run()
            original = cfg.state.read_bytes()
            for status, body, code in (
                    (200, '["github"]', "LOGIN_PROVIDERS_MISMATCH"),
                    (503, "unavailable", "LOGIN_PROVIDERS_UNAVAILABLE"),
                    (200, '{}', "LOGIN_PROVIDERS_UNAVAILABLE"),
                    (200, '["google","google"]', "LOGIN_PROVIDERS_UNAVAILABLE"),
                    (200, '["private content"]', "LOGIN_PROVIDERS_UNAVAILABLE"),
                    (200, 'invalid json', "LOGIN_PROVIDERS_UNAVAILABLE")):
                flags["providers"] = (status, body)
                for read_only in (True, False):
                    with self.assertRaisesRegex(Problem, code) as cm:
                        flow.Pipeline(cfg).run(read_only)
                    self.assertEqual(cm.exception.fields["status"], "blocked")
                    self.assertNotIn("private content", str(cm.exception.fields))
                    self.assertTrue(flags["open"])
            with patch.object(flow.Services, "request", side_effect=TimeoutError):
                with self.assertRaisesRegex(Problem, "LOGIN_PROVIDERS_UNAVAILABLE"):
                    flow.Pipeline(cfg).run()
            self.assertTrue(flags["open"])
            self.assertFalse(cfg.op.exists())
            self.assertEqual(cfg.state.read_bytes(), original)
            flags["providers"] = (200, '["google"]')
            self.assertEqual(flow.Pipeline(cfg).run()["code"], "NO_CHANGE")
            self.assertEqual(calls.count("start"), 1)

    def test_stale_record_and_read_only_failure(self):
        with ExitStack() as stack:
            cfg, flags, calls = self.fixture(stack)
            flow.Pipeline(cfg).run()
            with patch.object(flow, "verify", side_effect=Problem("MISSING", "Check receipt")):
                with self.assertRaises(Problem):
                    flow.Pipeline(cfg).run(True, details=True)
                self.assertTrue(flags["open"])
                self.assertEqual("NO_CHANGE", flow.Pipeline(cfg).run()["code"])
                flags["me"] = (503, "")
                with self.assertRaisesRegex(Problem, "HEALTH_UNAVAILABLE"):
                    flow.Pipeline(cfg).run()
                self.assertTrue(flags["open"])
                self.assertFalse(cfg.op.exists())
            atomic(cfg.op, dict(read_json(cfg.state), fingerprint="other"))
            with self.assertRaisesRegex(Problem, "UNFINISHED_DEPLOYMENT"):
                flow.Pipeline(cfg).run()
            self.assertEqual(calls.count("init"), 1)


class ProtocolUpgradeTest(unittest.TestCase):
    def test_existing_custom_pool_is_preserved_or_rejected_before_upgrade(self):
        from deployment.config import text_dimensions

        dims = [{"name": n} for n in ("model", "apiProvider", "host", "provider")]
        pool = dict(dimensions=dims)
        text_dimensions(pool)
        text_dimensions(pool)
        self.assertEqual(["messagesModel", "responsesModel"], [d["name"] for d in dims[4:]])
        self.assertTrue(all(d["multi-value"] and not d["required"] for d in dims[4:]))
        for extra in ({"name": "custom"}, {"name": "responsesModel"}):
            with self.subTest(extra=extra), self.assertRaises(Problem):
                text_dimensions(dict(dimensions=dims + [extra]))

    def test_managed_only_preflight_counts_installed_workers_once_and_omits_private_targets(self):
        from xa_llm_probe import protocol_upgrade

        data = {
            "/llm/supply/definitions": dict(apiProviders={"both": dict(protocol="anthropic_messages")}),
            "/llm/consumption/groups": dict(groups=[dict(channels={"both": {}})]),
            "/llm/supply/approvals": dict(approvals=[]),
            "/llm/supply": dict(apiProviders=dict(local=dict(definitionId="both", definitionRevision=1,
                                                            endpoint="https://example.invalid/secret")),
                                providers=dict(account=dict(installedWorkers=5), disabled=dict(installedWorkers=0))),
        }
        report = protocol_upgrade(data.__getitem__, True, {}, [{"name": "model"}])
        self.assertEqual([("both", 1)], report["managedVersions"])
        self.assertEqual(2, report["managedInstances"])
        self.assertEqual(5, report["expectedWorkerCount"])
        self.assertNotIn("secret", str(report))


class FleetTest(unittest.TestCase):
    def setUp(self):
        self.reviewed = {("supplier", "lab", "direct", "qwen")}
        self.rows = []
        self.expected = {"workers": {}, "recovery": []}
        for i in range(205):
            wid = f"worker{i}"
            key = digest(wid.encode())
            p = {
                "llm.hostKey": "lab",
                "llm.providerId": "first" if i < 100 else "second",
                "llm.replica": str(i + 1),
                "llm.apiProvider": "direct",
                "llm.definitionRevision": "2",
                "chat.models": '["model"]',
                "llm.qualifiedApiProvider": "qwen",
            }
            self.rows.append(
                dict(
                    workerId=wid,
                    workerProperties=p,
                    providerOwnerStatus="registered",
                    providerUserId="supplier",
                    endpointManagerId="runtime-websocket",
                )
            )
            self.expected["workers"][key] = [
                "lab",
                p["llm.providerId"],
                str(i + 1),
                "direct",
                "qwen",
                "2",
                ["model"],
                "supplier",
            ]
        self.expected["recovery"].append(digest(b"former"))
        self.rows.insert(0, dict(workerId="former", providerOwnerStatus="unassociated"))
        self.connected = True
        self.recovered = True
        self.batches = []

    def read(self, path, ids):
        if path.endswith(":preview"):
            self.assertEqual(ids, 1000)
            return dict(sampledCount=len(self.rows), unreadableCount=0, workers=self.rows)
        self.assertLessEqual(len(ids), 100)
        self.batches.append(len(ids))
        if "network-observe" in path:
            return {"statesByWorkerId": {i: "connected" if self.connected else "disconnected" for i in ids}}
        return {
            "statesByWorkerId": {
                i: "recovery" if self.recovered and i == "former" else "hot-score-overdue" for i in ids
            }
        }

    def test_smoke_route_alone_cannot_hide_a_new_disconnect(self):
        import xa_llm_probe as verify
        # This site has no strict manifest. Keep the old offline exception,
        # and do not repeatedly request all 205 identities during reconnect.
        self.rows.pop(0)
        offline = {"worker0"}
        reads = []

        def read(path, ids):
            if "network-observe" in path:
                reads.append(list(ids))
                return {"statesByWorkerId": {
                    w: "disconnected" if w in offline else "connected" for w in ids
                }}
            return self.read(path, ids)

        before = {}
        inventory(read, None, self.reviewed, snapshot=before)
        self.assertEqual(before["connected"], 204)
        offline.add("worker7")
        with patch.object(verify, "wait_for", lambda poll, timeout: poll()):
            with self.assertRaisesRegex(Problem, "BUSINESS_EVIDENCE") as blocked:
                inventory(read, None, self.reviewed, baseline=before, reconnect=True)
            self.assertEqual(blocked.exception.fields["actual"]["missingConnections"], 1)
        self.assertEqual(reads[-1], ["worker7"])

        def reconnect(poll, timeout):
            offline.remove("worker7")
            return poll()

        after = {}
        with patch.object(verify, "wait_for", reconnect):
            inventory(read, None, self.reviewed, baseline=before, snapshot=after, reconnect=True)
        self.assertEqual(reads[-1], ["worker7"])
        self.assertEqual(before, after)

    def test_connection_with_a_future_hold_does_not_authorize_the_smoke_call(self):
        import xa_llm_probe as verify
        checks = []
        selection = dict(channel="qwen", requests=[dict(model="model")])

        def read(path, ids):
            if "scheduling-observe" in path and not checks:
                return dict(statesByWorkerId=dict.fromkeys(ids, "held-hot"))
            return self.read(path, ids)

        def wait(poll, seconds):
            self.assertFalse(poll())
            checks.append(True)
            return poll()

        with patch.object(verify, "wait_for", wait):
            inventory(read, self.expected, self.reviewed, selection=selection, reconnect=True)
        self.assertTrue(checks)

    def test_full_sample_and_bounded_batches(self):
        result = inventory(self.read, self.expected, self.reviewed)
        self.assertEqual((206, 205, 1), (result["registered"], result["connected"], result["recovery"]))
        self.assertEqual(self.batches, [100, 100, 5, 100, 100, 6])

    def test_connection_shortfall_reports_each_reviewed_host_without_exposing_users(self):
        row = self.rows[-1]
        row["workerProperties"]["llm.hostKey"] = "small"
        self.expected["workers"][digest(row["workerId"].encode())][0] = "small"
        self.reviewed.add(("supplier", "small", "direct", "qwen"))
        self.rows.pop(1)  # absent registration

        def read(path, ids):
            page = self.read(path, ids)
            if "network-observe" in path and "worker1" in ids:
                page["statesByWorkerId"]["worker1"] = "disconnected"
            return page

        with self.assertRaises(Problem) as problem:
            inventory(read, self.expected, self.reviewed)
        report = problem.exception.fields
        self.assertEqual(205, report["expected"]["externalWorkers"])
        self.assertEqual([("lab", 204, 203, 202), ("small", 1, 1, 1)], [
            (h["host"], h["total"], h["registered"], h["connected"]) for h in report["actual"]["hosts"]
        ])
        self.assertIn("statusFile", report["nextAction"])
        self.assertNotIn("'supplier'", str(report))
        self.assertNotIn("worker1", str(report))

    def test_same_count_wrong_replica_or_supplier(self):
        for key, value in [
            ("llm.providerId", "first"),
            ("llm.replica", "other"),
            ("llm.definitionRevision", "3"),
            ("chat.models", '["different"]'),
            ("llm.hostKey", "other"),
        ]:
            with patch.dict(self.rows[-1]["workerProperties"], {key: value}):
                with self.assertRaises(Problem):
                    inventory(self.read, self.expected, self.reviewed)
        with patch.dict(self.rows[-1], providerUserId="other"):
            with self.assertRaises(Problem):
                inventory(self.read, self.expected, self.reviewed)
        self.connected = False
        with self.assertRaises(Problem):
            inventory(self.read, self.expected, self.reviewed)
        self.connected = True
        self.recovered = False
        with self.assertRaises(Problem):
            inventory(self.read, self.expected, self.reviewed)

    def test_history_requires_both_original_facts(self):
        def read(path):
            return {
                "rows": [
                    dict(callId=path.split("=")[-1], pricing="unpriced", call={"tokens": {"input": tokens}})
                ]
            }

        tokens = 17
        before = history(read, ["a", "b"])
        tokens = 18
        self.assertNotEqual(before, history(read, ["a", "b"]))
        with self.assertRaises(Problem):
            history(read, ["a", "a"])
        with self.assertRaises(Problem):
            history(lambda _: {"rows": []}, ["a", "b"])


class CallSelectionTest(unittest.TestCase):
    def setUp(self):
        self.activation = dict(operationId="one", activatedAt="2026-01-01T00:00:00+00:00")
        self.users = [dict(userId="member", hasAccessKey=False, enabled=True, role="member",effectivePermissions=["chat.use"],projectIds=["chat"])]
        self.rows = [
            dict(callId=entry, call=dict(entrypoint=entry, startedAt=1767225600000, userId="member",
                                        consumptionKeyId="private-key", messageId="message-" + entry,
                                        streaming=True, model="flash", actualApiProvider="direct"))
            for entry in ("playground", "native")
        ]
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.path = Path(folder.name) / "calls.json"

    def select(self, selection=None):
        def read(route):
            self.assertEqual("/llm/usage/history?scope=global&outcome=completed&limit=100", route)
            return dict(rows=self.rows)
        return select_calls(read, self.activation, self.users, self.path, selection)

    def test_proposal_is_not_consent_and_is_bound_to_activation_and_exact_persisted_rows(self):
        calls, proposal = self.select()
        self.assertEqual(["message-native", "message-playground"], calls)
        result = dict(callIds=["native", "playground"])
        with self.assertRaises(Problem) as problem:
            confirm_calls(self.activation, proposal, result, None)
        report = problem.exception.fields
        self.assertEqual(("pending_acceptance", "CONFIRM_CALLS"), (report["status"], report["code"]))
        self.assertNotIn("private-key", str(report))
        self.assertNotIn("message-native", str(report))
        choice = [report["actual"]["confirmation"]]
        confirm_calls(self.activation, proposal, result, choice)
        with self.assertRaises(Problem):
            confirm_calls(dict(self.activation, operationId="two"), proposal, result, choice)
        with self.assertRaises(Problem):
            confirm_calls(self.activation, proposal, dict(callIds=["other", "playground"]), choice)
        self.assertFalse(self.path.exists())

    def test_only_one_complete_member_pair_is_eligible(self):
        for change in (dict(startedAt=1767225599999), dict(consumptionKeyId="other"), dict(streaming=False),
                       dict(userId="admin"), dict(entrypoint="desktop")):
            with self.subTest(change=change), patch.dict(self.rows[0]["call"], change), self.assertRaises(Problem):
                self.select()
        self.rows.append(self.rows[0])
        with self.assertRaises(Problem):
            self.select()
        chosen = ["message-native", "message-playground"]
        self.assertEqual((chosen, None), self.select(chosen))

    def test_missing_playground_is_distinguished_from_a_missing_native_call(self):
        self.rows.pop(0)
        with self.assertRaises(Problem) as problem:
            self.select()
        self.assertEqual({"native": 1, "playground": 0},
                         problem.exception.fields["actual"]["recentCandidates"])

    @unittest.skipUnless(sys.platform == "linux", "requires POSIX file modes")
    def test_previous_private_file_cannot_authorize_a_new_activation(self):
        atomic(self.path, dict(operationId="one", native="first", playground="second"))
        self.assertEqual((["first", "second"], None), self.select())
        self.activation["operationId"] = "two"
        self.assertIsNotNone(self.select()[1])
