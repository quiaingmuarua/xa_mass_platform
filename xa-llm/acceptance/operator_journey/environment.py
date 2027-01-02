"""One disposable packaged installation. Only the supplier is simulated."""

import secrets
import subprocess
import sys
import threading
from argparse import Namespace
from contextlib import ExitStack, contextmanager
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler
from pathlib import Path

from archives import digest, local_receipt, read, require, verified_runtime
from candidate_host import stop_process
from isolated_gateway import IP, isolated_network, serve
from simulator_proof import Simulator
from standard_runtime import standard_runtime
from .lab import ENDPOINT, FLASH, HOST, ORIGIN, PRO, REASON


def proxy(sim):
    # The browser can add supply under a real, outstanding call without timing the UI.
    sim.deliver = threading.Event()
    sim.deliver.set()
    sim.agent_task = None
    class Origin(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_POST(self):
            # Claude Code selects the existing Messages beta variant. Forward
            # only the two exact targets understood by the simulator.
            if self.headers.get("Host") != ORIGIN:
                self.send_error(404)
                return
            task = sim.agent_task
            if task is not None:
                try:
                    task.reply(self,self.headers.get("Authorization"))
                except Exception:
                    # Do not log prompts, tool results, authorization headers or customer IDs.
                    self.send_error(400)
                return
            if self.path not in ("/v1/messages", "/v1/messages?beta=true"):
                self.send_error(404)
                return
            # Never forward consumer credentials or session headers.
            auth = self.headers.get("Authorization", "")
            if not auth.startswith("Bearer sk-fake-"):
                self.send_error(401)
                return
            conn = HTTPConnection("127.0.0.1", sim.port, timeout=45)
            try:
                conn.request(
                    "POST",
                    self.path,
                    self.rfile.read(int(self.headers["Content-Length"])),
                    {"Content-Type": "application/json", "Authorization": auth},
                )
                result = conn.getresponse()
                self.send_response(result.status)
                self.send_header("Content-Type", result.getheader("Content-Type"))
                self.end_headers()
                while chunk := result.read1(65536):
                    self.wfile.write(chunk)
                # Keep the HTTP response open after the last event. Worker delivery cannot
                # close or verify the final receipt until the browser releases this call.
                sim.deliver.wait(25)
            finally:
                conn.close()

    return Origin


@contextmanager
def installation(args, root, proof):
    isolated_network()
    args.candidate = local_receipt(args.runtime_zip, root / "local.json")
    receipt = read(args.candidate)
    if args.expected_commit:
        require(args.expected_commit == receipt["gitCommit"], "Wrong checkout")
    if args.expected_version:
        require(args.expected_version == receipt["version"], "Wrong version")
    runtime = verified_runtime(args, root / "runtime")
    frontend_dist = getattr(args, "frontend_dist", None)
    site = (Path(frontend_dist).resolve() / "llm/index.html") if frontend_dist else (runtime[0] / "frontend/dist/llm/index.html")
    require(site.is_file(), f"Missing built XA LLM entry at {site}; run pnpm run build:lab first")
    proof["llmHtmlSha256"] = digest(site)
    work = root / "work"
    work.mkdir(mode=0o700)
    (work / "hosts").write_text(f"127.0.0.1 localhost\n{IP} {ORIGIN}\n")
    snapshot = work / "quota.json"
    catalog = {
        "enabled": True,
        "channel-id": "project-rpc-llm-journey",
        "member-creation-enabled": True,
        "candidate-count": 16,
        "supply-policy": {
            "enabled": True,
            "check-interval": "2s",
            "instances": [
                {"host-key": HOST, "provider-id": "pro-a", "built-in": True, "quota-file": str(snapshot)}
            ],
        },
    }
    settings = Namespace(
        gateway_fixture=Path("distribution/server").resolve(),
        redis_image=None,
        managed=True,
        managed_host_key=HOST,
        provider_affinity=True,
        frontend_dist=frontend_dist,
    )
    markers = {k: "sk-fake-" + k for k in ("pro-a", "pro-b", "balance", "free", "max", "invalid")}
    markers["prompt"] = secrets.token_hex(18)
    with ExitStack() as stack:
        sim = Simulator(stack, root)
        key = work / "pro-a.key"
        key.write_text(markers["pro-a"])
        key.chmod(0o600)
        exporter = subprocess.Popen(
            [
                sys.executable,
                "-B",
                Path(__file__).resolve().parents[1] / "export_simulator_quota.py",
                "--base-url",
                sim.url,
                "--key-file",
                key,
                "--host-key",
                HOST,
                "--provider-id",
                "pro-a",
                "--output",
                snapshot,
                "--interval",
                "1",
            ]
        )
        stack.callback(stop_process, exporter)
        api, run, witness, gate, _ = stack.enter_context(
            standard_runtime(settings, work, markers, proof, runtime, catalog=catalog)
        )
        stack.enter_context(serve(gate, proxy(sim), threading.Event(), ORIGIN))
        yield api, run, witness, gate, sim, markers
        require(exporter.poll() is None, "Exporter stopped")
        secrets_in_log = (work / "server.log").read_bytes()
        require(not any(m.encode() in secrets_in_log for m in witness.markers.values()), "Private data in log")
