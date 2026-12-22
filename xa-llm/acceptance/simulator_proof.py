"""Drive a standalone simulator through SDK HTTP and the existing two-Host runtime fixture."""

from argparse import ArgumentParser, Namespace
from contextlib import contextmanager, ExitStack
from datetime import datetime, timezone
from http.client import HTTPConnection
import json
from pathlib import Path
import secrets
import subprocess
import sys
import tempfile
import time

import anthropic
from archives import runtime_inputs, verified_runtime, require
from candidate_host import CandidateHost, stop_process
from sdk_evidence import client
from standard_runtime import create_user, standard_runtime

HERE = Path(__file__).resolve().parent
FLASH, PRO = "fake-flash", "fake-pro"
A = "pro-a"


class Simulator:
    def __init__(self, stack, work):
        status = work / "simulator.json"
        child = subprocess.Popen(
            [
                sys.executable,
                "-B",
                HERE.parent / "provider-simulator/run.py",
                "--port",
                "0",
                "--status-file",
                status,
            ],
            stdout=subprocess.DEVNULL,
        )
        stack.callback(stop_process, child)
        end = time.monotonic() + 10
        while not status.exists():
            require(child.poll() is None and time.monotonic() < end, "Simulator unavailable")
            time.sleep(0.05)
        self.port = json.loads(status.read_text())["port"]
        self.url = f"http://127.0.0.1:{self.port}"

    def control(self, action="state", **values):
        conn = HTTPConnection("127.0.0.1", self.port, timeout=4)
        try:
            body = None if action == "state" else json.dumps(values)
            conn.request(
                "POST" if body else "GET",
                "/control/" + action,
                body,
                {"Content-Type": "application/json", "Origin": self.url},
            )
            response = conn.getresponse()
            require(response.status == 200, "Control rejected")
            return json.loads(response.read())
        finally:
            conn.close()

    def window(self, name, left):
        self.control("window", account=A, window=name, remaining=left)


def direct(sim):
    sim.control("behavior", account=A, tool=True, firstMs=1, intervalMs=1)
    key = "sk-fake-" + A
    with anthropic.Anthropic(base_url=sim.url, api_key=key, max_retries=0, timeout=6) as sdk:
        require([m.id for m in sdk.models.list()] == [FLASH, PRO, "fake-reasoning"], "Wrong SDK models")
        for streaming in (False, True):
            messages = [dict(role="user", content="synthetic probe")]

            def send():
                opts = dict(
                    model=FLASH,
                    max_tokens=32,
                    messages=messages,
                    tools=[dict(name="fake_lookup", input_schema={"type": "object"})],
                )
                if streaming:
                    with sdk.messages.stream(**opts) as response:
                        return response.get_final_message()
                return sdk.messages.create(**opts)

            first = send()
            block = first.content[0]
            require(first.stop_reason == "tool_use" and block.input == {"query": "example"}, "SDK tool call")
            messages.extend(
                [
                    dict(role="assistant", content=first.content),
                    dict(role="user", content=[dict(type="tool_result", tool_use_id=block.id, content="done")]),
                ]
            )
            final = send()
            require(
                final.stop_reason == "end_turn"
                and FLASH in final.content[0].text
                and final.usage.output_tokens == 12,
                "SDK tool follow-up",
            )
        for fault in ("before_error", "after_error"):
            sim.control("behavior", account=A, fault=fault)
            try:
                sdk.messages.create(model=FLASH, max_tokens=8, messages=[dict(role="user", content="probe")])
                raise AssertionError("Missing simulated error")
            except anthropic.APIStatusError as exc:
                require(exc.status_code == 503, "Wrong simulated failure")
    state = sim.control()
    require(
        [row["charged"] for row in state["recent"][:2]] == [1, 0] and state["stats"]["charged"] == 5,
        "Error accounting",
    )
    sim.control("reset")
    return dict(models=3, toolTurns=4, errorDebits=[0, 1])


def exercise(args, work, runtime, sim, stack, proof):
    secret = {k: secrets.token_hex(20) for k in ("prompt", "session")}
    keys = {name: "sk-fake-pro-" + name for name in ("a", "b")}
    path = work / "snapshot.json"
    source = work / "seat.key"
    source.write_text(keys["a"])
    settings = Namespace(
        gateway_fixture=args.gateway_fixture,
        redis_image=args.redis_image,
        provider_affinity=True,
        model_targets=[(FLASH, 8), (PRO, 12)],
        quota_file=path,
    )

    def export():
        child = subprocess.Popen(
            [
                sys.executable,
                "-B",
                HERE / "export_simulator_quota.py",
                "--base-url",
                sim.url,
                "--key-file",
                source,
                "--host-key",
                "quota-a",
                "--provider-id",
                "seat",
                "--output",
                path,
                "--interval",
                "0.25",
            ]
        )
        stack.callback(stop_process, child)
        return child

    exporter = export()
    api, run, witness, gate, _ = stack.enter_context(
        standard_runtime(settings, work, dict(secret, **keys), proof, runtime)
    )
    supplier = create_user(api, run, witness, "provider", supply=True)
    sdk = stack.enter_context(client(run.url, api.key))

    def start(tag, count, models):
        home = work / tag
        home.mkdir()
        host = CandidateHost(home, args.candidate_host, gate, supplier, {}, {}, api, run)
        stack.callback(host.stop)
        (host.dir / "seat.key").write_text(keys[tag])
        host.config.update(
            hostKey="quota-" + tag,
            apiProviders=dict(
                fake=dict(
                    endpoint=sim.url + "/v1/messages",
                    authentication="bearer",
                    modelMapping={m: m for m in models},
                )
            ),
            providers=dict(
                seat=dict(apiProvider="fake", models=models, maxParallel=count, apiKeyFile="seat.key")
            ),
        )
        aliases = tuple(tag + str(i) for i in range(count))
        host.aliases = {"seat": aliases}
        host.start_host()
        return set(host.connected(aliases).values())

    def state():
        return api.http(
            run.url,
            "/api/v1/llm/supply/cooldowns/observe",
            dict(hostKey="quota-a", providerId="seat", builtIn=False),
        )

    def wait(keep, reason=None, stale=False):
        def matched():
            row = state()
            policy = row["protection"]
            return (
                row["complete"]
                and row["matched"] == 8
                and row["cooling"] == 8 - keep
                and (
                    policy["status"] == "stale"
                    if stale
                    else policy["targetCapacity"] == keep and policy.get("reason") == reason
                )
            )

        run.wait_for(matched, 18, "simulated quota adjustment")

    receipts = {}

    @contextmanager
    def turn(expected, choice="independent"):
        session = choice != "independent"
        model = PRO if session else FLASH
        headers = {"x-xa-session-id": secret["session"]} if session else {}
        with sdk.messages.create(
            model=model,
            stream=True,
            max_tokens=32,
            extra_headers=headers,
            messages=[dict(role="user", content=secret["prompt"])],
        ) as response:
            info = response.response.headers
            worker = info["x-xa-worker-id"]
            require(worker in expected and info["x-xa-selection"] == choice, "Wrong selection " + choice)
            events = iter(response)
            start = next(events)
            require(
                start.type == "message_start" and any(e.type == "content_block_delta" for e in events),
                "Missing delta",
            )
            yield worker
            require(list(events)[-1].type == "message_stop", "Missing terminal")
            receipts[info["x-xa-message-id"]] = (worker, start.message.id, model)

    sim.control("behavior", account=A, firstMs=5, intervalMs=1, chunks=2)
    sim.control("behavior", account="pro-b", firstMs=5, intervalMs=1, chunks=2)
    home = start("a", 8, [FLASH, PRO])
    wait(8)
    with turn(home, "initial"):
        pass
    require(sim.control()["stats"]["charged"] == 3, "Wrong account consumption")
    peer = start("b", 4, [PRO])
    require(len(home | peer) == 12, "Duplicate identities")
    proof["capacity"] = []

    def capacity(n):
        with ExitStack() as held:
            active = {held.enter_context(turn(home)) for _ in range(n)}
            require(len(active) == n and sim.control()["stats"]["active"] == n, "Real in-flight mismatch")
            cooled = {
                r["workerId"]
                for r in run.workers("chat-workers")
                if r["platformProperties"].get("llm.cooldownUntil", 0)
                > datetime.now(timezone.utc).timestamp() * 1000
            }
            require(cooled == home - active, "Wrong eligible set")
            proof["capacity"].append(n)

    sim.control("behavior", account=A, intervalMs=150, chunks=24)
    capacity(8)
    for left, keep in [(20, 4), (5, 2)]:
        sim.window("5h", left)
        wait(keep, "5h")
        capacity(keep)
    sim.control("behavior", account=A, intervalMs=350)
    with turn(home):
        sim.window("5h", 0)
        wait(0, "5h")
        require(sim.control()["stats"]["active"] == 1, "Held turn lost")
        with turn(peer, "borrowed"):
            pass
    capacity(0)
    stop_process(exporter)
    wait(8, stale=True)
    export()
    wait(0, "5h")
    sim.window("7d", 0)
    sim.control("advance", hours=5)
    wait(0, "weekly")
    sim.control("advance", hours=163)
    wait(8)
    sim.control("behavior", account=A, intervalMs=150)
    capacity(8)
    sim.control("behavior", account=A, intervalMs=1, chunks=2)
    with turn(home, "reused"):
        pass
    require(run.network_connected(list(home | peer)), "Lost Workers")

    def observed():
        return api.http(run.url, "/api/v1/llm/usage")["recent"]

    run.wait_for(lambda: len(observed()) == len(receipts), 5, "verified Usage")
    observed_calls = sim.control()
    upstream = {r["id"]: r for r in observed_calls["recent"]}
    require(
        len(upstream) == len(receipts) == 26 and observed_calls["stats"]["completed"] == 26, "Call conservation"
    )
    require({r[1] for r in receipts.values()} == set(upstream), "Duplicate or missing upstream execution")
    for row in observed():
        worker, mid, model = receipts[row["messageId"]]
        event = upstream[mid]
        require(
            row["receiptVerified"]
            and row["terminalWritten"]
            and row["workerId"] == worker
            and row["model"] == model
            and event["account"] == ("pro-a" if worker in home else "pro-b")
            and event["model"] == model
            and event["charged"] == (3 if model == PRO else 1),
            "Mismatched delivery or charge",
        )
    proof.update(
        passed=True,
        calls=len(receipts),
        connected=len(home | peer),
        session=["initial", "borrowed", "reused"],
        staleRecovery=True,
        charged=observed_calls["stats"]["charged"],
    )


def main():
    parser = ArgumentParser(description=__doc__)
    runtime_inputs(parser, required=False)
    parser.add_argument("--sdk-only", action="store_true")
    for opt in ("candidate-host", "gateway-fixture", "output"):
        parser.add_argument("--" + opt, type=Path)
    parser.add_argument("--version")
    parser.add_argument("--commit")
    parser.add_argument("--redis-image")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as tmp, ExitStack() as stack:
        root = Path(tmp)
        sim = Simulator(stack, root)
        proof = dict(redis={}, sdk=direct(sim))
        if not args.sdk_only:
            work = root / "experiment"
            work.mkdir(mode=0o700)
            exercise(args, work, verified_runtime(args, root / "runtime"), sim, stack, proof)
    result = json.dumps(proof) + "\n"
    if args.output:
        args.output.write_text(result)
    else:
        print(result, end="")


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        import traceback

        frames = [f"{Path(f.filename).name}:{f.lineno}" for f in traceback.extract_tb(error.__traceback__)[-6:]]
        raise SystemExit(f"Simulator proof failed ({type(error).__name__}) at {frames}") from None
