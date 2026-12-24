"""Offline operation cut points. The package proof exercises real services separately."""

from contextlib import ExitStack
import os
from pathlib import Path
from types import SimpleNamespace
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[3]))
from deployment import database
from deployment.common import Problem, atomic, read_json
from deployment import pipeline as flow


class SchemaTest(unittest.TestCase):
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
            audit=root / "operations.log",
            tls=True,
            port=4567,
            contract=1,
            apps={"batch-checks": False},
        )
        seed = root / "seed"
        atomic(seed, b"admin")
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

        def initialize(_, action):
            if action == "init":
                self.assertFalse(flags["db"])
                flags["db"] = True
                calls.append("init")
            return inspect()

        def ctl(verb, unit):
            self.assertEqual((verb, unit), ("start", "runtime"))
            calls.append("start")
            flags["live"] = True

        def verify(svc, op, receipt):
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

    def test_stale_record_and_read_only_failure(self):
        with ExitStack() as stack:
            cfg, flags, calls = self.fixture(stack)
            flow.Pipeline(cfg).run()
            with patch.object(flow, "verify", side_effect=Problem("MISSING", "Check receipt")):
                with self.assertRaises(Problem):
                    flow.Pipeline(cfg).run(True)
                self.assertTrue(flags["open"])
                with self.assertRaises(Problem):
                    flow.Pipeline(cfg).run()
                self.assertFalse(flags["open"])
            atomic(cfg.op, dict(read_json(cfg.state), fingerprint="other"))
            with self.assertRaisesRegex(Problem, "UNFINISHED_DEPLOYMENT"):
                flow.Pipeline(cfg).run()
            self.assertEqual(calls.count("init"), 1)
