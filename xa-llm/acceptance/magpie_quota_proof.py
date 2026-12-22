"""Real Magpie with a synthetic upstream. Run in a fresh, isolated Linux network namespace."""

from argparse import ArgumentParser, Namespace
from collections import Counter
from contextlib import contextmanager, ExitStack
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler
import hashlib
import anthropic
import json
from pathlib import Path
import secrets
import subprocess
import tempfile
import threading
import time
import traceback
import zipfile

from archives import digest, verified_runtime, require
from candidate_host import stop_process
from isolated_gateway import IP, isolated_network, serve
from magpie_proof import BASE, SUPPLY, HOST, URL
from sdk_evidence import client
from simulator_proof import Simulator
from standard_runtime import standard_runtime

CLI_SHA = "28a9669f5f30f810537a4ed44d955d4249f63a786fba15d2af8b7a7668147cb5"
ACCOUNTS = {
    "sim-a": ("pro-a", 8, {"lab-a-flash": "fake-flash", "lab-a-pro": "fake-pro"}),
    "sim-b": ("pro-b", 4, {"lab-b-pro": "fake-pro"}),
    "sim-wallet": ("balance", 2, {"lab-c-reasoning": "fake-reasoning"}),
    "sim-free": ("free", 2, {"lab-d-flash": "fake-flash"}),
}
ROSTER = "/v1/magpie/accounts?models=1"
KEPT = "/v1/magpie/quotas?kept=1&holds=0"


class Gateway:
    def __init__(self, exe, home, sim, stack):
        require(digest(exe) == CLI_SHA, "Unexpected Magpie CLI")
        self.exe, self.home, self.sim = exe, home, sim
        self.env = dict(
            HOME=str(home), PATH="/usr/local/bin:/usr/bin:/bin", XDG_CONFIG_HOME=str(home), TMPDIR=str(home)
        )
        self.calls = Counter()
        for channel, (key, _, mapping) in ACCOUNTS.items():
            self.command(
                "provider",
                "add",
                channel,
                "anthropic=" + sim.url,
                "models=" + ",".join(mapping.values()),
                "key=sk-fake-" + key,
                "balance=" + sim.url + "/v1/usage",
                *(["balance.path=balance"] if key == "balance" else []),
            )
        self.token = self.command("gateway-key", "add", "lab")
        self.id = self.command("gateway-key", "list").splitlines()[-1].split()[0]
        self.command("gateway-key", "models", self.id, *[c + "/*" for c in ACCOUNTS])
        proc = subprocess.Popen(
            [exe, "serve", "--web=127.0.0.1:3430"],
            cwd=home,
            env=self.env,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        stack.callback(stop_process, proc)
        end = time.monotonic() + 10
        while True:
            try:
                self.read(KEPT, 403)
                break
            except ConnectionError:
                require(proc.poll() is None and time.monotonic() < end, "Magpie startup")
                time.sleep(0.1)
        self.command("gateway-key", "quotas", self.id, "on")
        self.read("/v1/magpie/quotas")
        before = sim.control()["usageReads"]
        accounts = self.read(ROSTER)
        cards = self.read(KEPT)
        require(before == sim.control()["usageReads"], "Cached query touched origin")
        require(
            len(accounts) == len(cards) == 4 and {a["provider"] for a in accounts if a["on"]} == set(ACCOUNTS),
            "Wrong accounts",
        )
        for a in accounts:
            matched = [q for q in cards if q.get("pin") == a["pin"] and q["provider"] == a["provider"]]
            require(len(matched) == 1 and matched[0]["readAt"], "Missing account binding")
            row = matched[0]
            if a["provider"] == "sim-wallet":
                require(float(row["balance"]) == 100, "Balance extraction")
            else:
                names = {"1 day"} if a["provider"] == "sim-free" else {"5 hours", "7 days"}
                require({w["name"] for w in row["windows"]} == names, "Subscription windows")

    def command(self, *params):
        p = subprocess.run([self.exe, *params], cwd=self.home, env=self.env, capture_output=True, timeout=25)
        require(p.returncode == 0, "Magpie CLI")
        return p.stdout.decode().strip()

    def read(self, path, expected=200, method="GET"):
        conn = HTTPConnection("127.0.0.1", 3425, timeout=20)
        try:
            conn.request(method, path, headers={"Authorization": "Bearer " + self.token})
            r = conn.getresponse()
            require(r.status == expected, "Unexpected gateway status")
            return json.loads(r.read()).get("data", [])
        finally:
            conn.close()

    def refresh(self):
        # Test driver only. The private namespace contains exclusively the four simulator accounts.
        time.sleep(max(0, getattr(self, "next_refresh", 0) - time.monotonic()))
        self.read("/v1/magpie/quotas/refresh", method="POST")
        self.next_refresh = time.monotonic() + 31
        return self.read(KEPT)

    def proxy(self):
        gateway = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_GET(self):
                require(
                    self.path in {"/v1/models", KEPT, ROSTER}
                    and self.command == "GET"
                    or self.path == "/v1/messages"
                    and self.command == "POST",
                    "Unexpected operation",
                )
                require(
                    self.headers.get("Authorization") == "Bearer " + gateway.token
                    and not self.headers.get("X-Magpie-Account"),
                    "Unexpected gateway credential",
                )
                gateway.calls[self.path] += 1
                conn = HTTPConnection("127.0.0.1", 3425, timeout=65)
                try:
                    headers = {
                        k: v
                        for k, v in self.headers.items()
                        if k.lower() not in ("host", "connection", "accept-encoding")
                    }
                    body = (
                        self.rfile.read(int(headers.get("Content-Length", self.headers.get("Content-Length", 0))))
                        if self.command == "POST"
                        else None
                    )
                    conn.request(self.command, self.path, body, headers)
                    r = conn.getresponse()
                    self.send_response(r.status)
                    self.send_header("Content-Type", r.getheader("Content-Type", "application/json"))
                    self.end_headers()
                    while chunk := r.read1(65536):
                        self.wfile.write(chunk)
                finally:
                    conn.close()

            do_POST = do_GET

        return Handler


def provision(http, token):
    defs = SUPPLY + "/definitions"
    groups = BASE + "/consumption/groups"

    def define(kind, name, **body):
        return http(
            defs + "/" + kind,
            dict(revision=http(defs)["revision"], operation="create", id=name, **body),
            expected=201,
        )

    def edit(path, **body):
        return http(
            SUPPLY + path,
            dict(revision=http(SUPPLY)["revision"], **body),
            expected=201 if path in ("/channels/reference", "/instances") else 200,
        )

    def save(**body):
        rev = http(groups)
        request = dict(revision=rev["revision"], definitionRevision=rev["definitionRevision"], **body)
        review = http(groups + "/review", request)
        http(groups, dict(request, confirmation=review["confirmation"]))

    found = http(SUPPLY + "/magpie/discover", dict(gatewayUrl=URL, apiKey=token))
    models = {m["id"] for group in found["providers"] for m in group["models"]}
    routes = {}
    for c, (_, count, mapping) in ACCOUNTS.items():
        maker = "maker-" + c
        define("model-providers", maker, displayName=maker)
        for name in mapping:
            define("models", name, modelProvider=maker)
        targets = {m: c + "/" + v for m, v in mapping.items()}
        require(set(targets.values()) <= models, "Missing discovery")
        info = define(
            "channels",
            c,
            displayName=c,
            addressMode="fixed",
            authentication="bearer",
            endpoint=URL + "/v1/messages",
            modelMapping=targets,
        )
        edit(
            "/channels/reference",
            id=c,
            definitionId=c,
            definitionRevision=info["apiProviders"][c]["definitionRevision"],
        )
        edit("/instances", id=c, apiProvider=c, models=list(mapping), apiKey=token, maxParallel=count)
        edit("/instances/" + c + "/enable")
        routes[maker] = dict(channel=c, models=list(mapping))
    key = http(BASE + "/members", dict(userId="tester", displayName="Lab"), expected=201)["accessKey"]
    save(
        group=dict(
            id="labgroup", name="Lab", revision=0, description="", enabled=True, recommended=False, routes=routes
        )
    )
    save(userId="tester", groupId="labgroup")
    return key, http(BASE + "/keys", dict(name="lab"), key=key)["token"], edit


def exercise(args, root, stack, proof, runtime):
    sim = Simulator(stack, root)
    gateway = Gateway(args.magpie.resolve(), root, sim, stack)
    print("Verified four real Magpie providers, restricted key and cached readings", flush=True)
    work = root / "work"
    work.mkdir()
    (work / "hosts").write_text(f"127.0.0.1 localhost\n{IP} {HOST}\n")
    models = {m: k for k, (_, _, mapping) in ACCOUNTS.items() for m in mapping}
    catalog = {
        "enabled": True,
        "channel-id": "project-rpc-llm-magpie",
        "member-creation-enabled": True,
        "default-model": "lab-a-flash",
        "models": [dict(id=m) for m in models],
        "candidate-count": 16,
    }
    settings = Namespace(
        gateway_fixture=args.gateway_fixture,
        redis_image=None,
        magpie=True,
        provider_affinity=True,
        magpie_origin=URL,
    )
    markers = dict(gateway=gateway.token, prompt=secrets.token_hex(24))
    markers.update({c: "sk-fake-" + v[0] for c, v in ACCOUNTS.items()})
    api, run, witness, gate, _ = stack.enter_context(
        standard_runtime(settings, work, markers, proof, runtime, catalog=catalog)
    )
    stack.enter_context(serve(gate, gateway.proxy(), threading.Event(), HOST))

    def http(path, body=None, **kw):
        result = api.http(run.url, path, body, **kw)
        require(gateway.token not in json.dumps(result), "Gateway key leaked")
        return result

    key, personal, edit = provision(http, gateway.token)
    witness.add_credentials({"tester": key, "personal": personal})
    sdk = stack.enter_context(client(run.url, personal))
    require({m.id for m in sdk.models.list()} == set(models), "Model access")

    def roster():
        return {w["workerId"]: w["workerProperties"]["llm.providerId"] for w in run.workers("chat-workers")}

    run.wait_for(lambda: len(roster()) == 16, 20, "managed supply")
    before = roster()
    require(Counter(before.values()) == {k: v[1] for k, v in ACCOUNTS.items()}, "Roster")
    require(not gateway.calls[KEPT] and not gateway.calls[ROSTER], "Implicit quota query")

    def view(c):
        return http(SUPPLY + "/cooldowns/observe", dict(hostKey="quota-local", providerId=c, builtIn=True))

    def wait(c, target, mode="protect", reason=None, seconds=95):
        def ok():
            if seconds > 100 and time.monotonic() >= gateway.next_refresh + 10:
                gateway.refresh()
            time.sleep(0.8)
            row = view(c)
            policy = row.get("protection") or {}
            return (
                row["complete"]
                and policy.get("queryStatus") == "ok"
                and policy.get("mode") == mode
                and policy.get("targetCapacity") == target
                and policy.get("reason") == reason
                and row["cooling"] == (ACCOUNTS[c][1] - target if mode == "protect" else 0)
            )

        try:
            run.wait_for(ok, seconds, "protection")
        except TimeoutError:
            row = view(c)
            p = row.get("protection") or {}
            print(
                "Observed",
                c,
                row["cooling"],
                p.get("queryStatus"),
                p.get("reason"),
                p.get("targetCapacity"),
                flush=True,
            )
            raise

    receipts = {}

    def record(mid, model):
        rows = http(BASE + "/usage?messageId=" + mid, key=key)["recent"]
        require(len(rows) == 1, "Missing usage")
        row = rows[0]
        c = models[model]
        require(
            row["receiptVerified"]
            and row["terminalWritten"]
            and row["model"] == model
            and row["actualApiProvider"] == row["requestedApiProvider"] == c == before[row["workerId"]]
            and row["upstreamRequestModel"] == c + "/" + ACCOUNTS[c][2][model],
            "Route mismatch",
        )
        receipts[mid] = model

    def params(m):
        return dict(model=m, max_tokens=40, messages=[dict(role="user", content=markers["prompt"])])

    @contextmanager
    def stream(m):
        with sdk.messages.create(stream=True, **params(m)) as response:
            it = iter(response)
            require(any(e.type == "content_block_delta" for e in it), "Missing delta")
            yield response.response.headers["x-xa-worker-id"]
            require(list(it)[-1].type == "message_stop", "Missing terminal")
            record(response.response.headers["x-xa-message-id"], m)

    for c, (account, _, _) in ACCOUNTS.items():
        sim.control("behavior", account=account, firstMs=5, intervalMs=10, chunks=4)
    for m in models:
        response = sdk.messages.with_raw_response.create(**params(m))
        require(response.parse().stop_reason == "end_turn", "Native JSON")
        record(response.headers["x-xa-message-id"], m)
    require(
        [
            a["stats"].get("charged", 0)
            for a in sim.control()["accounts"]
            if a["id"] in ("pro-a", "pro-b", "balance", "free")
        ]
        == [4, 3, 5, 1],
        "Account debits",
    )
    print("Verified 16 Workers and personal-key routing", flush=True)
    gateway.refresh()
    for c in ACCOUNTS:
        edit("/instances/" + c + "/configure", quota=dict(mode="observe", source="magpie"))
    for c in ACCOUNTS:
        if c == "sim-wallet":
            run.wait_for(
                lambda: (view(c).get("protection") or {}).get("queryStatus") == "display_only", 75, "Wallet"
            )
            require(view(c)["protection"]["magpie"]["balance"] == 95, "Balance")
            continue
        wait(c, ACCOUNTS[c][1], "observe")
        current = view(c)["protection"]["magpie"]
        edit(
            "/instances/" + c + "/configure",
            quota=dict(
                mode="protect", source="magpie", accountWindows=["daily"] if c == "sim-free" else ["5h", "weekly"]
            ),
            confirmation=current["confirmation"],
        )
    wait("sim-a", 8)
    proof["capacity"] = []

    def capacity(n):
        # Drive the other channels too. B offers the same upstream model as A
        # but must use an independent account throughout the experiment.
        for name, _, _ in ACCOUNTS.values():
            sim.control("behavior", account=name, intervalMs=260, chunks=32)
        with ExitStack() as held:
            active = {held.enter_context(stream("lab-a-flash")) for _ in range(n)}
            for channel, (_, count, mapping) in list(ACCOUNTS.items())[1:]:
                others = {held.enter_context(stream(next(iter(mapping)))) for _ in range(count)}
                require(others == {i for i, c in before.items() if c == channel}, "Other channel shrank")
            cooled = {
                r["workerId"]
                for r in run.workers("chat-workers")
                if r["platformProperties"].get("llm.cooldownUntil", 0) > time.time() * 1000
            }
            require(
                len(active) == n and cooled == {i for i, c in before.items() if c == "sim-a"} - active, "Capacity"
            )
            require(sim.control()["stats"]["active"] == n + 8, "Simulator occupancy")
        proof["capacity"].append(n)
        print("Occupied", n, 4, 2, 2, flush=True)

    capacity(8)
    for amount, count in [(20, 4), (5, 2)]:
        sim.window("5h", amount)
        gateway.refresh()
        wait("sim-a", count, reason="5h")
        capacity(count)
    # Hold a real streaming turn across the next scheduled observation. The claim
    # precedes exhaustion and the stream lasts 31 seconds under its 60s lease.
    next_check = view("sim-a")["protection"]["checkedAt"] / 1000 + 60
    time.sleep(max(0, next_check - time.time() - 18))
    sim.control("behavior", account="pro-a", intervalMs=1000, chunks=32)
    with stream("lab-a-flash"):
        sim.window("5h", 0)
        gateway.refresh()
        wait("sim-a", 0, reason="5h", seconds=28)
        require(sim.control()["stats"]["active"] == 1, "In-flight inference lost")
    capacity(0)
    denied = gateway.calls["/v1/messages"]
    try:
        sdk.messages.create(**params("lab-a-flash"))
        raise AssertionError("Unexpected cross-channel execution")
    except anthropic.APIStatusError as err:
        require(err.status_code == 504, "No-supply outcome")
    require(denied == gateway.calls["/v1/messages"], "Implicit fallback")
    sim.control("window", account="free", window="1d", remaining=0)
    sim.window("7d", 0)
    sim.control("advance", hours=5)
    gateway.refresh()
    wait("sim-a", 0, reason="weekly")
    wait("sim-free", 0, reason="daily")
    print("Weekly and daily still exhausted", flush=True)
    sim.control("advance", hours=19)
    gateway.refresh()
    require(view("sim-a")["cooling"] == 8, "Weekly lost during day rollover")
    run.wait_for(lambda: view("sim-free")["protection"].get("targetCapacity") == 2, 85, "Daily rollover")
    sim.control("advance", hours=144)
    gateway.refresh()
    wait("sim-a", 8, seconds=245)
    wait("sim-free", 2, seconds=185)
    capacity(8)
    final = sim.control()
    require(
        roster() == before and gateway.calls["/v1/messages"] == len(receipts) == final["stats"]["completed"],
        "Call accounting",
    )
    charged = Counter(
        (ACCOUNTS[models[actual]][0], ACCOUNTS[models[actual]][2][actual]) for actual in receipts.values()
    )
    require(
        charged == Counter((r["account"], r["model"]) for r in final["recent"] if r["result"] == "completed"),
        "Crossed account",
    )
    require(all(r["charged"] == final["models"][r["model"]]["cost"] for r in final["recent"]), "Debits")
    require(gateway.token.encode() not in (work / "server.log").read_bytes(), "Gateway secret in log")
    proof.update(
        stage="complete",
        charged=final["stats"]["charged"],
        calls=len(receipts),
        workers=16,
        providers=4,
        magpie=CLI_SHA,
        passed=True,
        inFlightCompleted=True,
        isolatedChannels=True,
        dayReset=True,
        weeklyReset=True,
    )


def main():
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("--runtime-zip", type=Path, required=True)
    parser.add_argument("--magpie", type=Path, required=True)
    parser.add_argument("--gateway-fixture", type=Path, default=Path("distribution/server"))
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    isolated_network()
    proof = {"redis": {}}
    with tempfile.TemporaryDirectory() as tmp, ExitStack() as stack:
        root = Path(tmp)
        archive = args.runtime_zip
        with zipfile.ZipFile(archive) as z:
            manifest = json.loads(
                z.read(next(n for n in z.namelist() if n.endswith("/manifest.json") and n.count("/") == 1))
            )
            jar = z.read(next(n for n in z.namelist() if n.endswith("/" + manifest["serverJar"])))
        args.candidate = root / "local.json"
        args.candidate.write_text(
            json.dumps(
                dict(
                    version=manifest["version"],
                    gitCommit=manifest["gitCommit"],
                    archives=dict(runtime=dict(sha256=digest(archive))),
                    serverJarSha256=hashlib.sha256(jar).hexdigest(),
                )
            )
        )
        exercise(args, root, stack, proof, verified_runtime(args, root / "runtime"))
    require(
        proof["redis"]["complete"]
        and proof["redis"]["positiveControl"]
        and not any(proof["redis"]["hitCounts"].values()),
        "Redis privacy",
    )
    args.output.write_text(json.dumps(proof) + "\n")


if __name__ == "__main__":
    try:
        main()
    except Exception as e:
        print(
            "Lab failure",
            type(e).__name__,
            [f"{Path(f.filename).name}:{f.lineno}" for f in traceback.extract_tb(e.__traceback__)[-7:]],
        )
        raise SystemExit(1) from None
