from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
import http.client
import json
from pathlib import Path
import sys
import tempfile
import threading
import time
import unittest

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
sys.path.insert(0, str(ROOT.parent / "acceptance"))
from simulator.accounts import Call, Problem, Simulation
from simulator.server import Server
from simulator.video import DOUBAO, DRAFT_MODEL, FAST, PATH as VIDEO
import export_simulator_quota as exporter

FLASH = "fake-flash"
A = "pro-a"
B = "pro-b"
MARKER = "NEVER_PERSIST_THIS_STRING"


class ClockTest(unittest.TestCase):
    def setUp(self):
        self.sec = 0
        self.epoch = datetime(2026, 1, 1, tzinfo=timezone.utc)
        self.sim = Simulation(lambda: self.sec * 10**9, lambda: self.epoch + timedelta(seconds=self.sec))

    def spend(self, who=A):
        call = Call(account=who, model=FLASH)
        self.sim.admit(call)
        self.sim.finish(call)

    def windows(self, who=A):
        data = self.sim.usage(who)
        self.assertEqual(exporter.timestamp(data["observedAt"]), self.epoch + timedelta(seconds=self.sec))
        return {w["window"]: (w["remaining"], exporter.timestamp(w["reset_at"])) for w in data["rate_limits"]}

    def test_projection_boundary_and_skipping_many_periods(self):
        self.spend()
        self.spend("free")
        initial = self.windows()
        self.sec = 60
        self.assertEqual(initial, self.windows())
        self.sim.control("advance", {"hours": 5})
        self.assertEqual(self.windows()["5h"], (100, self.epoch + timedelta(hours=5)))
        self.assertEqual(self.windows()["7d"], (499, self.epoch + timedelta(hours=163)))
        self.assertEqual(self.windows("free")["1d"][0], 19)
        self.sim.control("advance", {"hours": 24})
        self.assertEqual(self.windows("free")["1d"][0], 20)
        self.assertEqual(self.windows()["7d"][0], 499)
        self.spend()
        self.sec = 3600
        self.assertEqual(self.windows()["5h"][0], 100)
        self.sim.control("advance", {"hours": 168 * 300})
        self.assertEqual(self.windows()["7d"][0], 500)
        self.assertTrue(all(reset > self.epoch + timedelta(hours=1) for _, reset in self.windows().values()))

    def test_no_partial_debit_and_advance_during_execution(self):
        self.sim.control("window", dict(account=A, window="7d", remaining=2))
        with self.assertRaises(Problem):
            self.sim.admit(Call(account=A, model="fake-pro"))
        self.assertEqual(self.windows()["5h"][0], 100)
        call = Call(account=A, model=FLASH)
        self.sim.admit(call)
        with self.assertRaises(Problem):
            self.sim.control("reset", {})
        self.sim.control("advance", {"hours": 5})
        self.sim.finish(call)
        self.assertEqual(self.windows()["5h"][0], 100)
        self.assertEqual(self.windows()["7d"][0], 1)
        self.assertEqual(self.sim.state()["stats"]["charged"], 1)

    def test_concurrent_clock_and_debits_preserve_week(self):
        with ThreadPoolExecutor(8) as clients:
            jobs = [clients.submit(self.spend) for _ in range(24)]
            jobs.insert(2, clients.submit(self.sim.control, "advance", {"hours": 5}))
            for job in jobs:
                job.result()
        self.assertEqual(self.windows()["7d"][0], 476)
        self.assertEqual(self.sim.state()["stats"]["charged"], 24)

    def test_video_progress_uses_existing_clock_and_keeps_terminal_results(self):
        video = self.sim.videos

        def request(method, path=VIDEO):
            return video.request(
                A, method, path, dict(model="fake-seedance", content=[dict(type="text", text="demo")]), "http://local"
            )

        path = VIDEO + "/" + request("POST")["id"]
        second = VIDEO + "/" + request("POST")["id"]
        request("DELETE", second)
        self.assertEqual(request("GET", path)["status"], "queued")
        self.sec = 2
        self.assertEqual(request("GET", path)["status"], "running")
        self.sec = 6
        self.assertEqual(request("GET", path)["status"], "succeeded")
        self.sim.control("video", dict(account=A, mode="failed"))
        self.assertEqual(request("GET", second)["status"], "cancelled")
        self.assertEqual(request("GET", path)["status"], "succeeded")
        self.assertEqual(request("GET", VIDEO + "/" + request("POST")["id"])["status"], "failed")
        self.sim.control("reset", {})
        self.assertEqual(self.sim.state()["videos"]["count"], 0)

    def test_history_is_bounded_independently_of_totals(self):
        for _ in range(510):
            self.spend("unlimited")
        snapshot = self.sim.state()
        self.assertEqual(len(snapshot["recent"]), 500)
        self.assertEqual(snapshot["stats"]["executed"], 510)
        self.assertEqual(snapshot["models"][FLASH]["stats"]["charged"], 510)
        self.sim.control("reset", {})
        self.assertEqual(self.sim.state()["recent"], [])


class HTTPTest(unittest.TestCase):
    def setUp(self):
        self.server = Server(0)
        self.thread = threading.Thread(target=self.server.serve_forever, args=(0.02,))
        self.thread.start()
        self.addCleanup(self.stop)
        self.set_behavior(firstMs=0, intervalMs=0, chunks=3)

    def stop(self):
        if not self.thread.is_alive():
            return
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(2)
        self.assertFalse(self.thread.is_alive())
        self.assertFalse(self.server.clients)

    def connection(self):
        return http.client.HTTPConnection("127.0.0.1", self.server.server_port, timeout=4)

    def query(self, path, body=None, who=A, headers=None, method=None):
        conn = self.connection()
        try:
            auth = {"Authorization": "Bearer sk-fake-" + who} if who else {}
            if body is not None:
                auth.update({"Content-Type": "application/json", "Origin": self.server.origin})
            auth.update(headers or {})
            conn.request(
                method or ("POST" if body is not None else "GET"),
                path,
                json.dumps(body) if body is not None else None,
                auth,
            )
            result = conn.getresponse()
            return result.status, result.read()
        finally:
            conn.close()

    def read(self, path="/control/state", who=A):
        code, raw = self.query(path, who=who)
        self.assertEqual(code, 200)
        return json.loads(raw)

    def control(self, action, **params):
        self.assertEqual(self.query("/control/" + action, params)[0], 200)

    def set_behavior(self, **settings):
        self.control("behavior", account=A, **settings)

    @staticmethod
    def body(**kwargs):
        return dict(dict(model=FLASH, max_tokens=16, messages=[dict(role="user", content=MARKER)]), **kwargs)

    def call(self, who=A, **kwargs):
        return self.query("/v1/messages", self.body(**kwargs), who)

    def test_video_account_scope_and_controls(self):
        body = dict(model="fake-seedance", content=[dict(type="text", text=MARKER)])
        self.assertEqual(self.query(VIDEO, body, who=None)[0], 401)
        self.assertEqual(self.query(VIDEO, body, who="free")[0], 403)
        self.assertEqual(self.query(VIDEO, dict(body, callback_url="https://example.com"))[0], 400)
        self.control("video", account=A, mode="queued")
        code, payload = self.query(VIDEO, body)
        self.assertEqual(code, 200)
        task = json.loads(payload)["id"]
        path = VIDEO + "/" + task
        self.assertEqual(self.read(path)["status"], "queued")
        self.assertNotIn(MARKER, repr(self.server.sim.videos.tasks))
        self.assertNotIn(MARKER, str(self.read()))
        self.assertEqual(self.query(path, who=B)[0], 404)
        self.assertEqual(self.query(path, who=B, method="DELETE")[0], 404)
        search = VIDEO + "?filter.task_ids=" + task + "&filter.task_ids=unknown"
        self.assertEqual(self.read(search, who=B)["total"], 0)
        self.control("video", account=A, mode="running")
        self.assertEqual(self.read(search)["items"][0]["status"], "running")
        self.assertEqual(self.query(path, method="DELETE")[0], 400)
        self.control("video", account=A, mode="succeeded")
        result = self.read(path)
        self.assertGreater(result["usage"]["total_tokens"], 0)
        url = result["content"]["video_url"]
        self.assertEqual(url, self.server.origin + "/demo.mp4")
        code, media = self.query("/demo.mp4", who=None)
        self.assertEqual((code, media[4:8]), (200, b"ftyp"))
        self.assertEqual(self.query(path, method="DELETE")[0], 200)
        self.assertEqual(self.query(path)[0], 404)
        self.assertEqual(self.read()["videos"]["count"], 0)
        self.assertEqual(self.read()["stats"].get("executed", 0), 0)

    def test_doubao_only_accepts_native_create_and_owned_task_detail(self):
        offered = {m["id"] for m in self.read("/v1/models")["data"]}
        self.assertTrue({FAST, "doubao-seedance-2-5-flash-261115"}.issubset(offered))
        for who, headers in ((A, {"anthropic-version": "2023-06-01"}), (None, {"x-api-key": "sk-fake-" + A})):
            code, response = self.query("/v1/models", who=who, headers=headers)
            self.assertEqual(code, 200)
            self.assertFalse(any("seedance" in m["id"] for m in json.loads(response)["data"]))
        self.control("video", account=A, mode="running")
        body = dict(model=FAST, content=[dict(type="text", text=MARKER)],
                    resolution="480p", generate_audio=False, duration=4, ratio="16:9")
        code, raw = self.query(DOUBAO, body)
        self.assertEqual(code, 200)
        tid = json.loads(raw)["id"]
        path = DOUBAO + "/" + tid
        self.assertEqual(self.query(DOUBAO + "?page_num=1&page_size=1")[0], 405)
        self.assertEqual(self.query(path, who=B)[0], 404)
        self.assertEqual(self.query(path, method="DELETE")[0], 405)
        self.assertEqual(self.query(VIDEO + "/" + tid)[0], 404)
        self.assertEqual(self.read(VIDEO)["total"], 0)
        self.assertEqual(self.read(path)["status"], "running")
        self.control("video", account=A, mode="succeeded")
        row = self.read(path)
        self.assertEqual((row["id"], row["status"]), (tid, "succeeded"))
        self.assertEqual(row["resolution"], "480p")
        self.assertIs(row["generate_audio"], False)
        self.assertEqual(row["content"]["video_url"], self.server.origin + "/demo.mp4")
        self.assertNotIn(MARKER, repr(self.server.sim.videos.tasks))

    def test_doubao_draft_is_a_separate_480p_task_without_conversion(self):
        body = dict(model=DRAFT_MODEL, content=[dict(type="text", text=MARKER)], draft=True, resolution="480p")
        for route, request in (
            (VIDEO, body), (DOUBAO, dict(body, model=FAST)),
            (DOUBAO, dict(body, model="doubao-seedance-2-5-flash-261115")),
            (DOUBAO, dict(body, resolution="720p")),
            (DOUBAO, dict(body, draft=False, content=[dict(type="draft_task", draft_task={"id": "other"})])),
        ):
            self.assertEqual(self.query(route, request)[0], 400)
        self.assertEqual(self.read()["videos"]["count"], 0)
        self.control("video", account=A, mode="succeeded")
        code, raw = self.query(DOUBAO, body)
        self.assertEqual(code, 200)
        task = self.read(DOUBAO + "/" + json.loads(raw)["id"])
        self.assertIs(task["draft"], True)
        self.assertEqual(task["resolution"], "480p")
        self.assertEqual(self.read()["videos"]["count"], 1)

    def test_model_access_and_key_headers(self):
        self.assertEqual(self.query("/v1/models", who=None, headers={"x-api-key": "sk-fake-pro-a"})[0], 200)
        self.assertEqual(self.query("/v1/models", who=A, headers={"x-api-key": "sk-fake-free"})[0], 401)
        for user in (None, "invalid", "missing"):
            self.assertEqual(self.call(user)[0], 401)
        self.assertEqual(len(self.read("/v1/models", "free")["data"]), 1)
        self.assertEqual(self.call("free", model="fake-pro")[0], 403)
        self.assertEqual(self.call("exhausted")[0], 429)
        self.assertEqual(len(self.read("/v1/models", "exhausted")["data"]), 3)
        self.assertEqual(self.call(model="not-registered")[0], 400)
        self.assertEqual(self.call(messages=[])[0], 400)
        self.assertEqual(self.read()["stats"].get("charged", 0), 0)

    def test_control_origin_host_size_and_numbers(self):
        for headers in (
            {"Origin": "http://other.test"},
            {"Host": "other.test"},
            {"Sec-Fetch-Site": "cross-site"},
            {"Content-Type": "text/plain"},
        ):
            self.assertIn(self.query("/control/advance", {"hours": 5}, headers=headers)[0], (403, 415))
        for hours in (0, -1, True, 1.5, 10**20):
            self.assertEqual(self.query("/control/advance", {"hours": hours})[0], 400)
        self.assertEqual(self.read()["hours"], 0)
        conn = self.connection()
        conn.request(
            "POST",
            "/v1/messages",
            None,
            {
                "Content-Type": "application/json",
                "x-api-key": "sk-fake-pro-a",
                "Content-Length": str(2 * 1024 * 1024 + 1),
            },
        )
        self.assertEqual(conn.getresponse().status, 413)
        conn.close()

    def test_delivery_and_usage_evidence_are_independent(self):
        self.set_behavior(fault="missing_final_usage", once=False)
        code, raw = self.call(stream=True)
        self.assertEqual(code, 200)
        self.assertIn(b"event: message_stop", raw)
        self.assertIn(b"event: content_block_delta", raw)
        self.assertNotIn(b"output_tokens", raw.split(b"event: message_delta")[1])
        self.assertGreater(json.loads(self.call()[1])["usage"]["output_tokens"], 0)
        self.set_behavior(fault="cache_read")
        self.assertEqual(json.loads(self.call()[1])["usage"]["cache_read_input_tokens"], 7)

    def test_responses_and_shared_charges(self):
        result = json.loads(self.call(max_tokens=1)[1])
        self.assertEqual(result["stop_reason"], "max_tokens")
        self.assertEqual(result["usage"]["output_tokens"], 1)
        status, stream = self.call(stream=True, model="fake-pro")
        self.assertEqual(status, 200)
        self.assertEqual(stream.count(b"event: content_block_delta"), 3)
        self.assertTrue(stream.endswith(b"\n\n"))
        self.assertIn(b"event: message_stop", stream)
        self.assertEqual(self.call(model="fake-reasoning")[0], 200)
        self.assertEqual([w["remaining"] for w in self.read("/v1/usage")["rate_limits"]], [91, 491])
        self.assertEqual(self.read("/v1/usage", B)["rate_limits"][0]["remaining"], 100)
        self.assertEqual(self.read()["stats"]["charged"], 9)
        self.assertNotIn(MARKER, str(self.read()))
        self.assertNotIn("sk-fake-", str(self.read()))

    def test_one_winner_and_one_shot_failure(self):
        self.control("window", account=A, window="5h", remaining=1)
        with ThreadPoolExecutor(8) as pool:
            barrier = threading.Barrier(8)

            def attempt(_):
                barrier.wait(3)
                return self.call()[0]

            self.assertCountEqual(pool.map(attempt, range(8)), [200] + [429] * 7)
            self.control("restore", account=A)
            self.set_behavior(fault="before_error")
            self.assertCountEqual(pool.map(attempt, range(8)), [503] + [200] * 7)
        self.assertEqual(self.read()["stats"]["charged"], 8)

    def test_charged_and_uncharged_failures(self):
        for fault, status in (
            ("unauthorized", 401),
            ("rate_limit", 429),
            ("before_error", 503),
            ("after_error", 503),
        ):
            self.set_behavior(fault=fault)
            self.assertEqual(self.call()[0], status)
        self.assertEqual(self.read()["stats"]["charged"], 1)
        self.set_behavior(fault="disconnect")
        with self.assertRaises(http.client.RemoteDisconnected):
            self.call()
        for fault in ("stream_drop", "stream_error"):
            self.set_behavior(fault=fault)
            self.assertEqual(self.call()[0], 200)
            status, raw = self.call(stream=True)
            self.assertEqual(status, 200)
            self.assertNotIn(b"message_stop", raw)
            self.assertEqual(b"event: error" in raw, fault == "stream_error")
        self.assertEqual(self.read()["stats"]["charged"], 6)
        self.set_behavior(fault="before_error", once=False)
        self.assertEqual([self.call()[0] for _ in range(2)], [503, 503])

    def test_experiment_defaults_and_restore_do_not_erase_consumption(self):
        self.control("restore", account="exhausted")
        self.assertEqual(self.call("exhausted")[0], 200)
        self.control("defaults", account="exhausted")
        self.assertEqual(self.call("exhausted")[0], 429)
        self.assertEqual(self.read()["stats"]["charged"], 1)
        self.control("reset")
        self.assertFalse(self.read()["recent"])

    def test_shutdown_interrupts_waiting_handlers(self):
        self.set_behavior(firstMs=120000)
        conn = self.connection()
        self.addCleanup(conn.close)
        conn.request(
            "POST",
            "/v1/messages",
            json.dumps(
                dict(stream=True, model=FLASH, max_tokens=4, messages=[dict(role="user", content="wait")])
            ),
            {"x-api-key": "sk-fake-pro-a", "Content-Type": "application/json"},
        )
        response = conn.getresponse()
        self.addCleanup(response.close)
        self.assertEqual(response.status, 200)
        self.stop()
        self.assertEqual(self.server.sim.state()["stats"]["active"], 0)
        self.assertNotIn(b"message_stop", response.read())

    def test_balance_and_atomic_export(self):
        self.control("balance", account="balance", amount=2)
        self.assertEqual(self.call("balance", model="fake-pro")[0], 429)
        self.control("recharge", account="balance", amount=10)
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            args = type(
                "Args",
                (),
                dict(
                    port=self.server.server_port,
                    key_file=home / "key",
                    output=home / "quota",
                    host_key="lab",
                    provider_id="pro",
                ),
            )()
            args.key_file.write_text("sk-fake-balance\n")
            exporter.publish(args)
            old = args.output.read_bytes()
            self.assertEqual(json.loads(old)["balance"], {"remaining": 12, "reference": 100})
            args.key_file.write_text("sk-fake-invalid")
            with self.assertRaises(ValueError):
                exporter.publish(args)
            self.assertEqual(args.output.read_bytes(), old)
            args.key_file.write_text("sk-fake-pro-a")
            exporter.publish(args)
            self.assertEqual([w["id"] for w in json.loads(args.output.read_bytes())["windows"]], ["5h", "weekly"])

    def test_full_execution_capacity_does_not_starve_control_or_freeze_the_clock(self):
        self.set_behavior(firstMs=120000)
        sockets = []
        try:
            for _ in range(64):
                conn = self.connection()
                conn.request(
                    "POST",
                    "/v1/messages",
                    json.dumps(self.body(stream=True)),
                    {"x-api-key": "sk-fake-pro-a", "Content-Type": "application/json"},
                )
                response = conn.getresponse()
                self.assertEqual(response.status, 200)
                sockets.append((conn, response))
            self.assertEqual(self.call()[0], 503)
            self.assertEqual(self.read("/health")["status"], "ok")
            self.assertEqual(self.read("/v1/usage")["rate_limits"][0]["remaining"], 36)
            self.assertEqual(self.query("/control/reset", {})[0], 409)
            self.control("advance", hours=5)
            self.assertEqual(self.read()["stats"]["active"], 64)
            self.assertEqual(self.read("/v1/usage")["rate_limits"][0]["remaining"], 100)
        finally:
            for conn, response in sockets:
                response.close()
                conn.close()
        until = time.monotonic() + 4
        while self.read()["stats"]["active"] and time.monotonic() < until:
            time.sleep(0.02)
        self.assertEqual(self.read()["stats"]["cancelled"], 64)
        self.assertEqual(self.read()["stats"]["charged"], 64)
