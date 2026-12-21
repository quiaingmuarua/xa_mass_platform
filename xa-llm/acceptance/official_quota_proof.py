"""Local-only. Run under unshare -n with only lo and no external route. No vendor keys or traffic."""

from argparse import ArgumentParser, Namespace
from contextlib import ExitStack, contextmanager
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import secrets
import socket
import ssl
import subprocess
import tempfile
import threading

from archives import runtime_inputs, verified_runtime
from messages_proof import check
from sdk_evidence import client
from standard_runtime import standard_runtime

IP = "11.10.10.42"
PATH = "/api/v1/llm/supply"
TARGETS = {
    "go": ("opencode.ai", "/inference/go/anthropic/v1/messages", "/inference/go/v1/usage"),
    "deep": ("api.deepseek.com", "/anthropic/v1/messages", "/user/balance"),
}


class Origin:
    def __init__(self):
        self.keys = {k: secrets.token_hex(24) for k in TARGETS}
        self.gets = {k: 0 for k in TARGETS}
        self.cost = 0
        self.posts = []
        self.errors = 0
        self.hold = threading.Event()

    @contextmanager
    def serve(self, gate):
        origin = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def identify(self, index):
                for name, (host, post, get) in TARGETS.items():
                    if (
                        self.headers["Host"] == host
                        and self.path == (post, get)[index]
                        and self.headers["Authorization"] == "Bearer " + origin.keys[name]
                        and self.headers["x-api-key"] is None
                    ):
                        return name
                origin.errors += 1
                self.send_error(403)

            def do_GET(self):
                name = self.identify(1)
                if not name:
                    return
                origin.gets[name] += 1
                when = (datetime.now(timezone.utc) + timedelta(hours=3)).isoformat()
                data = (
                    dict(
                        usage={
                            w: dict(
                                percent=origin.cost if w == "rolling" else 0,
                                status="rate-limited" if w == "rolling" and origin.cost == 100 else "ok",
                                resetsAt=when,
                            )
                            for w in ("rolling", "weekly", "monthly")
                        }
                    )
                    if name == "go"
                    else dict(
                        is_available=True,
                        balance_infos=[
                            dict(
                                currency="CNY",
                                total_balance="18.70",
                                granted_balance="2.50",
                                topped_up_balance="16.20",
                            )
                        ],
                    )
                )
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(json.dumps(data).encode())

            def do_POST(self):
                name = self.identify(0)
                if not name:
                    return
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                origin.posts.append(name)
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream")
                self.end_headers()

                def send(kind, **fields):
                    event = json.dumps(dict(type=kind, **fields))
                    self.wfile.write(f"event: {kind}\ndata: {event}\n\n".encode())

                send(
                    "message_start",
                    message=dict(
                        id="msg_local",
                        type="message",
                        role="assistant",
                        model=body["model"],
                        content=[],
                        stop_reason=None,
                        stop_sequence=None,
                        usage=dict(input_tokens=2, output_tokens=0),
                    ),
                )
                send("content_block_start", index=0, content_block=dict(type="text", text=""))
                send("content_block_delta", index=0, delta=dict(type="text_delta", text="ok"))
                if body["messages"][-1]["content"].endswith("hold"):
                    for _ in range(120):
                        if origin.hold.wait(0.2):
                            break
                        send("ping")
                send("content_block_stop", index=0)
                send(
                    "message_delta",
                    delta=dict(stop_reason="end_turn", stop_sequence=None),
                    usage=dict(output_tokens=1),
                )
                send("message_stop")

        cert, ext = gate.directory / "official.crt", gate.directory / "official.ext"
        ext.write_text("subjectAltName=DNS:api.deepseek.com,DNS:opencode.ai\nextendedKeyUsage=serverAuth\n")
        gate._openssl(
            "x509",
            "-req",
            "-in",
            str(gate.directory / "server.csr"),
            "-CA",
            str(gate.ca_file),
            "-CAkey",
            str(gate.directory / "ca.key"),
            "-CAcreateserial",
            "-days",
            "1",
            "-extfile",
            str(ext),
            "-out",
            str(cert),
        )
        with ThreadingHTTPServer((IP, 443), Handler) as server:
            tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            tls.load_cert_chain(cert, gate.directory / "server.key")
            server.socket = tls.wrap_socket(server.socket, server_side=True)
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                yield
            finally:
                self.hold.set()
                server.shutdown()
                thread.join(5)


def exercise(args, root, runtime, managed):
    work = root / ("managed" if managed else "file")
    work.mkdir(mode=0o700)
    (work / "hosts").write_text(f"127.0.0.1 localhost\n{IP} api.deepseek.com opencode.ai\n")
    proof = {"redis": {}}
    settings = Namespace(
        gateway_fixture=args.gateway_fixture,
        redis_image=None,
        official_quota=True,
        provider_affinity=True,
        model_targets=[("shared", 12), ("exclusive", 8)],
    )
    origin = Origin()
    channels = {
        name: dict(
            endpoint="https://" + host + path,
            authentication="bearer",
            modelMapping={model: model for model in (["shared", "exclusive"] if name == "go" else ["shared"])},
        )
        for name, (host, path, _) in TARGETS.items()
    }
    policies = {"go": dict(mode="protect"), "deep": dict(mode="observe", currency="CNY", referenceBalance=100)}
    with ExitStack() as stack:

        def builtin(gate):
            stack.enter_context(origin.serve(gate))
            providers = {}
            for name, key in origin.keys.items():
                path = work / f"{name}.key"
                path.write_text(key)
                providers[name] = dict(
                    apiProvider=name,
                    maxParallel=200 if name == "go" else 4,
                    models=list(channels[name]["modelMapping"]),
                    apiKeyFile=path.name,
                    quota=policies[name],
                )
            path = work / "host.json"
            path.write_text(json.dumps(dict(hostKey="quota-local", apiProviders=channels, providers=providers)))
            return path

        api, run, _, gate, _ = stack.enter_context(
            standard_runtime(settings, work, origin.keys, proof, runtime, built_in=None if managed else builtin)
        )

        def edit(path, **data):
            rev = api.http(run.url, PATH)["revision"]
            api.http(
                run.url,
                PATH + path,
                dict(revision=rev, **data),
                expected=201 if path in ("/channels", "/instances") else 200,
            )

        def state(name="go"):
            return api.http(
                run.url, PATH + "/cooldowns/observe", dict(hostKey="quota-local", providerId=name, builtIn=True)
            )

        def wait(name, count, ready, mode):
            def applied():
                row = state(name)
                p = row.get("protection") or {}
                return (
                    row["matched"] == count
                    and row["complete"]
                    and p.get("queryStatus") == "ok"
                    and p["targetCapacity"] == ready
                    and p["mode"] == mode
                    and row["cooling"] == (count - ready if mode == "protect" else 0)
                )

            try:
                run.wait_for(applied, 85, f"quota {name}, capacity {ready}")
            except Exception:
                row = state(name)
                p = row.get("protection") or {}
                print(
                    "quota timeout",
                    name,
                    origin.gets,
                    row.get("matched"),
                    row.get("cooling"),
                    p.get("queryStatus"),
                    p.get("targetCapacity"),
                    flush=True,
                )
                raise

        if managed:
            stack.enter_context(origin.serve(gate))
            for name, qty in [("go", 8), ("deep", 4)]:
                edit("/channels", id=name, **channels[name])
                edit(
                    "/instances",
                    id=name,
                    apiProvider=name,
                    models=list(channels[name]["modelMapping"]),
                    maxParallel=qty,
                    apiKey=origin.keys[name],
                    quota=policies[name],
                )
            check(sum(origin.gets.values()) == 0, "Disabled instances queried")
            edit("/instances/go/enable")
        wait("go", 8 if managed else 200, 8 if managed else 200, "protect")
        check(origin.gets["go"] == 1 and not origin.errors, "More than one GET per instance")
        check(
            not api.http(run.url, "/api/v1/llm/usage")["recent"] and not origin.posts,
            "Quota check submitted inference",
        )
        check(not api.http(run.url, "/api/v1/projects/chat/tasks")["tasks"], "Quota check created Task")
        if not managed:
            wait("deep", 4, 2, "observe")
            check(origin.gets["deep"] == 1, "Repeated observation")
            return dict(fileReplicas=204, queries=origin.gets)

        sdk = stack.enter_context(client(run.url, api.key))
        session = secrets.token_hex(24)
        messages = {}

        def ids():
            return {r["workerId"]: r["workerProperties"]["llm.providerId"] for r in run.workers("chat-workers")}

        @contextmanager
        def turn(choice=None, hold=False):
            text = secrets.token_hex(12) + ("-hold" if hold else "-run")
            with sdk.messages.create(
                model="shared" if choice else "exclusive",
                max_tokens=32,
                stream=True,
                extra_headers={"x-xa-session-id": session} if choice else {},
                messages=[dict(role="user", content=text)],
            ) as stream:
                headers = stream.response.headers
                worker = headers["x-xa-worker-id"]
                if choice:
                    check(headers["x-xa-selection"] == choice, f"Expected session selection {choice}")
                events = iter(stream)
                check(any(e.type == "content_block_delta" for e in events), "No body")
                try:
                    yield worker
                finally:
                    if hold:
                        origin.hold.set()
                    check(list(events)[-1].type == "message_stop", "Missing terminal")
                    messages[headers["x-xa-message-id"]] = worker

        with turn("initial"):
            pass
        edit("/instances/deep/enable")
        wait("deep", 4, 2, "observe")
        before = ids()
        check(len(before) == 12, "Incomplete worker roster")

        def ready(provider):
            pool = api.http(
                run.url,
                "/api/v1/runtime-view/worker-groups/chat-workers/pools:observe",
                dict(poolName="chat-model-target", bucketLimit=50, sampleLimit=50),
            )
            return any(w["ready"] and before.get(w["workerId"]) == provider for w in pool["samples"])

        results = []
        for percent, keep in [(0, 8), (80, 4), (95, 2), (100, 0)]:
            if percent:
                origin.cost = percent
                if percent == 80:
                    with turn(hold=True):
                        edit("/instances/go/configure", quota=dict(mode="observe"))
                        wait("go", 8, keep, "observe")
                        edit("/instances/go/configure", quota=dict(mode="protect"))
                        wait("go", 8, keep, "protect")
                else:
                    wait("go", 8, keep, "protect")
            check(before == ids(), "Worker identity changed")
            origin.hold.clear()
            with ExitStack() as occupied:
                active = {occupied.enter_context(turn(hold=True)) for _ in range(keep)}
                check(len(active) == keep and all(before[w] == "go" for w in active), "Wrong active capacity")
                results.append(keep)
                origin.hold.set()
            print("held", keep, flush=True)
        with turn("borrowed") as worker:
            check(before[worker] == "deep", "No borrowing")
        origin.cost = 0
        run.wait_for(
            lambda: state()["cooling"] == 0 and state()["protection"]["targetCapacity"] == 8, 235, "natural recovery"
        )
        origin.hold.clear()
        with ExitStack() as occupied:
            # Expiry restores eligibility. Drive refill with real demand on Go's exclusive model.
            active = {occupied.enter_context(turn(hold=True))}
            run.wait_for(lambda: ready("go"), 15, "recovered Go inventory")
            with turn("reused") as worker:
                check(before[worker] == "go", "No return")
            active.update(occupied.enter_context(turn(hold=True)) for _ in range(7))
            check(len(active) == 8 and all(before[w] == "go" for w in active), "Missing recovered capacity")
            results.append(len(active))
            origin.hold.set()
        edit("/instances/go/configure", quota=dict(mode="off"))
        check("protection" not in state(), "Off retained observation")
        check(before == ids() and not origin.errors, "Wrong identity or endpoint")
        recent = api.http(run.url, "/api/v1/llm/usage")["recent"]
        check(
            len(recent) == len(messages) == len(origin.posts)
            and all(
                row["terminalWritten"] and row["receiptVerified"] and messages[row["messageId"]] == row["workerId"]
                for row in recent
            ),
            "Unverified delivery",
        )
        return dict(managedReplicas=len(before), calls=len(messages), capacity=results, queries=origin.gets)


if __name__ == "__main__":
    parser = ArgumentParser(description=__doc__)
    runtime_inputs(parser)
    parser.add_argument("--gateway-fixture", type=Path, required=True)
    parser.add_argument("--mode", choices=["file", "managed", "both"], default="both")
    args = parser.parse_args()
    check(
        socket.if_nameindex() == [(1, "lo")] and not Path("/proc/net/route").read_text().splitlines()[1:],
        "Run only in a new private network namespace without routes",
    )
    subprocess.run(["ip", "link", "set", "lo", "up"], check=True)
    subprocess.run(["ip", "addr", "add", IP + "/32", "dev", "lo"], check=True)
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        runtime = verified_runtime(args, root / "runtime")
        for mode in ("file", "managed"):
            if args.mode in ("both", mode):
                print(json.dumps(exercise(args, root, runtime, mode == "managed")), flush=True)
