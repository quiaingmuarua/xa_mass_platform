"""Two real Hosts and a packaged Runtime. The only account with a quota is synthetic."""
from argparse import ArgumentParser, Namespace
from contextlib import contextmanager, ExitStack
from datetime import datetime, timedelta, timezone
import json
from pathlib import Path
import secrets
import tempfile
import threading
from uuid import uuid4

from archives import runtime_inputs, verified_runtime
from candidate_host import CandidateHost
from messages_proof import upstream, check
from sdk_evidence import client
from shared_capacity import Origin
from standard_runtime import standard_runtime, create_user


class MeteredOrigin(Origin):
    """One account across models and replicas. Test time advances only the synthetic reset windows."""
    def __init__(self, path):
        super().__init__(["exclusive", "shared"])
        self.path = path
        self.remaining = [100, 1000, 500]
        self.hours = 0
        self.cost = 1
        self.rejected = 0
        self.publishing = True
        self.stop = threading.Event()

    def publish(self):
        if not self.publishing:
            return
        now = datetime.now(timezone.utc)
        windows = [dict(id=name, limit=limit, remaining=self.remaining[i],
                        resetAt=(now + timedelta(hours=width - self.hours % width)).isoformat())
                   for i, (name, limit, width) in enumerate([("5h", 100, 5), ("weekly", 1000, 168)])]
        data = dict(schemaVersion=1, hostKey="quota-a", providerId="seat",
                    observedAt=now.isoformat(), windows=windows,
                    balance=dict(remaining=self.remaining[2], reference=500))
        temp = self.path.with_suffix(".tmp")
        temp.write_text(json.dumps(data))
        temp.replace(self.path)

    def advance(self, hours=0, *, recharge=False):
        with self.lock:
            for i, (width, limit) in enumerate([(5, 100), (168, 1000)]):
                if self.hours // width != (self.hours + hours) // width:
                    self.remaining[i] = limit
            self.hours += hours
            if recharge:
                self.remaining[2] = 500
            self.publish()

    @contextmanager
    def snapshots(self):
        def heartbeat():
            while not self.stop.wait(.25):
                with self.lock:
                    self.publish()
        self.publish()
        thread = threading.Thread(target=heartbeat, daemon=True)
        thread.start()
        try:
            yield
        finally:
            self.stop.set()
            thread.join(3)

    @contextmanager
    def call(self, model, prompt, raw):
        with self.lock:
            allowed = min(self.remaining) >= self.cost
            if allowed:
                self.remaining = [v - self.cost for v in self.remaining]
                self.cost = 1
                self.publish()
            else:
                self.rejected += 1
        if not allowed:
            yield None
            return
        with super().call(model, prompt, raw) as slot:
            yield slot


def exercise(args, work, runtime):
    work.mkdir(mode=0o700)
    a = MeteredOrigin(work / "quota.json")
    b = Origin(["shared"])
    settings = Namespace(gateway_fixture=args.gateway_fixture, redis_image=args.redis_image,
                         provider_affinity=True, model_targets=[("shared", 12), ("exclusive", 8)], quota_file=a.path)
    proof = {"redis": {}, "capacity": []}
    keys = {key: secrets.token_hex(24) for key in ("a", "b", "session", "prompt")}
    with ExitStack() as stack:
        stack.enter_context(a.snapshots())
        api, run, witness, gate, _ = stack.enter_context(standard_runtime(settings, work, keys, proof, runtime))
        supplier = create_user(api, run, witness, "provider", supply=True)
        sdk = stack.enter_context(client(run.url, api.key))

        def start(tag, count, origin):
            home = work / tag
            home.mkdir()
            host = CandidateHost(home, args.candidate_host, gate, supplier, {}, {}, api, run)
            stack.callback(host.stop)
            url, _ = stack.enter_context(upstream(gate, keys[tag], capacity=origin))
            (host.dir / "seat.key").write_text(keys[tag])
            host.config.update(hostKey="quota-" + tag, providers={"seat": dict(endpoint=url, models=origin.models,
                                maxParallel=count, authentication="bearer", apiKeyFile="seat.key")})
            aliases = tuple(tag + str(i) for i in range(count))
            host.aliases = {"seat": aliases}
            host.start_host()
            return set(host.connected(aliases).values())

        def state():
            return api.http(run.url, "/api/v1/llm/supply/cooldowns/observe",
                            dict(hostKey="quota-a", providerId="seat", builtIn=False))

        def wait(keep, status):
            def matches():
                row = state()
                policy = row["protection"]
                return (row["complete"] and row["matched"] == 8 and row["cooling"] == 8 - keep
                        and policy["status"] == status and (status == "stale" or policy["targetCapacity"] == keep))
            run.wait_for(matches, 15, f"capacity {keep} ({status})")

        receipts = {}
        @contextmanager
        def call(expected, selection, *, hold=False, session=False):
            msg = keys["prompt"] + uuid4().hex + ("-hold" if hold else "")
            model = "shared" if session else "exclusive"
            with sdk.messages.create(model=model, messages=[dict(role="user", content=msg)], max_tokens=32,
                    extra_headers={"x-xa-session-id": keys["session"]} if session else {}, stream=True) as stream:
                headers = stream.response.headers
                worker = headers["x-xa-worker-id"]
                check(worker in expected and headers["x-xa-selection"] == selection, "Wrong provider or selection")
                events = iter(stream)
                check(any(e.type == "content_block_delta" and e.delta.text == "首段" for e in events), "Missing text")
                try:
                    yield worker
                finally:
                    if hold:
                        a.calls[msg].release.set()
                    tail = list(events)
                    check(tail and tail[-1].type == "message_stop", "Unverified native terminal")
                    receipts[headers["x-xa-message-id"]] = worker

        home = start("a", 8, a)
        wait(8, "normal")
        with call(home, "initial", session=True):
            pass
        peer = start("b", 4, b)
        check(len(home | peer) == 12, "Duplicate worker identity")

        def capacity(n):
            with ExitStack() as held:
                active = {held.enter_context(call(home, "independent", hold=True)) for _ in range(n)}
                check(len(active) == n and a.active == n, "Concurrent capacity")
                cooled = {r["workerId"] for r in run.workers("chat-workers")
                          if r["platformProperties"].get("llm.cooldownUntil", 0) > datetime.now().timestamp()*1000}
                check(cooled == home - active, "Cooling set differs from actual supply")
                proof["capacity"].append(n)

        capacity(8)
        for left, keep in [(20, 4), (5, 2)]:
            a.cost = a.remaining[0] - left
            with call(home, "independent"):
                pass
            wait(keep, "protecting")
            capacity(keep)
        a.cost = a.remaining[0]
        with call(home, "independent", hold=True):
            wait(0, "exhausted")
            check(a.active == 1, "In-flight stream was lost")
            with call(peer, "borrowed", session=True):
                pass
        capacity(0)
        with a.lock:
            a.publishing = False
        wait(8, "stale")
        with a.lock:
            a.publishing = True
        wait(0, "exhausted")
        with a.lock:
            a.remaining[1:] = [0, 0]
        a.advance(5)
        run.wait_for(lambda: state()["protection"]["reason"] == "weekly", 10, "weekly limit")
        a.advance(163)
        run.wait_for(lambda: state()["protection"]["reason"] == "balance", 10, "empty balance")
        wait(0, "exhausted")
        a.advance(recharge=True)
        wait(8, "normal")
        capacity(8)
        with call(home, "reused", session=True):
            pass
        check(run.network_connected(list(home | peer)), "Lost Worker connection")
        check(not a.rejected and not a.unexpected and not b.unexpected and len(b.calls) == 1, "Unexpected request")
        rows = api.http(run.url, "/api/v1/llm/usage")["recent"]
        check(len(rows) == len(receipts) == len(a.calls) + len(b.calls) and
              all(r["receiptVerified"] and r["terminalWritten"] and receipts[r["messageId"]] == r["workerId"]
                  for r in rows), "Missing or duplicate execution")
        proof.update(passed=True, calls=len(rows), connected=len(home | peer), peerCalls=len(b.calls),
                     staleRecovery=True, session=["initial", "borrowed", "reused"])
    return proof


if __name__ == "__main__":
    parser = ArgumentParser(description=__doc__)
    runtime_inputs(parser)
    parser.add_argument("--candidate-host", type=Path, required=True)
    parser.add_argument("--gateway-fixture", type=Path, required=True)
    parser.add_argument("--redis-image", default="redis:7.4.10")
    parser.add_argument("--commit")
    parser.add_argument("--version")
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    try:
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            result = exercise(args, root / "quota", verified_runtime(args, root / "runtime"))
    except Exception as error:
        # Keep credentials, request bodies, file locations and exception text private.
        import traceback
        frames = [f"{Path(f.filename).name}:{f.lineno}" for f in traceback.extract_tb(error.__traceback__)[-5:]]
        raise SystemExit(f"Quota proof failed ({type(error).__name__}) at {frames}") from None
    if args.output:
        args.output.write_text(json.dumps(result) + "\n")
    else:
        print(json.dumps(result))
