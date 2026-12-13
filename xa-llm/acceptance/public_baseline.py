"""Manual staging workload. Run from a trusted operator machine with a temporary consumer key."""
import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from datetime import datetime, timezone
import hashlib
import http.client
import json
import math
import os
from pathlib import Path
import subprocess
import sys
import time
from uuid import uuid4

from run_provider_proof import (MODEL as A, LARGE_MODEL as B, ProofFailure, TRACE_CAUSES,
                                free_port, parse_metrics, require)

URL = "https://staging.xamass.net"
PROVIDERS = {A: "provider-a", B: "provider-b"}
SSH = ["ssh", "-oBatchMode=yes", "-oStrictHostKeyChecking=yes", "-oConnectTimeout=10"]
SHORT = "请只回答一个字：好。"
LONG = "请用中文逐行列出一百个城市，每行包含一个城市的详细特色，持续输出。"
TERMINALS = {"complete", "execution", "upstream_failed", "cancelled", "deadline", "shutdown", "worker-disconnected"}


def now():
    return datetime.now(timezone.utc).isoformat()


def digest(value):
    return hashlib.sha256(value.encode()).hexdigest()


def observe(target, role):
    data = subprocess.run([*SSH, "--", target, "python3", "-B", "-", role],
                          input=Path(__file__).with_name("staging_observer.py").read_bytes(),
                          capture_output=True, timeout=60, check=True)
    return json.loads(data.stdout)


def snapshot(args):
    runtime = observe(args.runtime_ssh, "runtime")
    host = observe(args.host_ssh, "host")
    require(Counter(host["models"].values()) == Counter({A: 2, B: 1}), "Unexpected Host topology")
    require(runtime["models"] == host["models"], "Missing verified routes or mismatched properties")
    return {"runtime": runtime, "host": host}


def read_metrics(port):
    # The Provider may expire keep-alive while a turn or an idle window runs.
    # Keep the SSH session, but open one loopback HTTP connection per sample.
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=3)
    try:
        connection.request("GET", "/metrics", headers={"Connection": "close"})
        with connection.getresponse() as response:
            require(response.status == 200, "Provider metrics unavailable")
            return parse_metrics(response)
    finally:
        connection.close()


@contextmanager
def metrics_tunnel(target):
    ports = {A: free_port(), B: free_port()}
    while ports[A] == ports[B]:
        ports[B] = free_port()
    forwards = [f"-L127.0.0.1:{port}:127.0.0.1:{remote}" for port, remote in zip(ports.values(), (8080, 8081))]
    proc = subprocess.Popen([*SSH, "-oExitOnForwardFailure=yes", "-NT", *forwards, "--", target],
                            stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL)
    try:
        with ThreadPoolExecutor(max_workers=2) as pool:
            def sample():
                require(proc.poll() is None, "SSH tunnel stopped")
                return dict(zip(ports, pool.map(read_metrics, ports.values())))

            deadline = time.monotonic() + 15
            while True:
                try:
                    sample()
                    break
                except OSError:
                    if time.monotonic() >= deadline:
                        raise
                    time.sleep(.25)
            yield sample
    finally:
        if proc.poll() is None:
            proc.terminate()
        proc.wait(timeout=10)


def idle(sample):
    end = time.monotonic() + 10
    while True:
        readings = sample()
        if all(not active and not queued for _, active, queued in readings.values()):
            return {m: v[0] for m, v in readings.items()}
        require(time.monotonic() < end, "Provider did not become idle")
        time.sleep(.15)


def receipt(result, model, models):
    # Client validates framing, sequence, byte count, digest and bound identity.
    stages = {event["stage"]: event for event in result.trace}
    require("admitted" in stages, "Missing admission trace")
    bound = stages.get("worker_bound")
    worker = digest(result.worker_id) if result.worker_id else None
    if worker or bound:
        require(bound and bound["workerId"] == result.worker_id and models.get(worker) == model,
                "Wrong Worker binding")
    if result.provider is not None:
        require(result.provider == PROVIDERS[model], "Wrong model Provider")
    if result.outcome == "complete":
        require(worker and result.sha256 and result.chunks and result.provider, "Incomplete success receipt")
    cause = stages.get("worker_failure", {}).get("cause")
    reason = result.reason or result.outcome
    return dict(admitted=True, workerIdSha256=worker, provider=result.provider,
                terminal=reason if reason in TERMINALS else "other",
                workerFailure=cause if cause in TRACE_CAUSES else None,
                stages={name: v["atMs"] for name, v in stages.items()},
                bindingMillis=bound["atMs"] - stages["admitted"]["atMs"] if bound else None,
                firstDataMillis=result.first_data_ms, elapsedMillis=result.elapsed_ms,
                chunks=result.chunks, bytes=result.bytes, receiptVerified=result.outcome == "complete")


def measure(client, models, row, messages, stop):
    from xa_llm import AdmissionError
    started = time.monotonic()
    row.update(observedAt=now(), stopRequested=False, admitted=False)
    try:
        with client.infer(messages, row["model"]) as turn:
            row["admitted"] = True
            for event in turn:
                if stop and event.type == "data" and not row["stopRequested"]:
                    row.update(stopRequested=True, _stopAt=time.monotonic(), stopAfterBytes=len(event.data.encode()),
                               stopMillis=round(1000 * (time.monotonic() - started)))
                    turn.cancel()
            row.update(receipt(turn.result, row["model"], models))
            return turn.result.text
    except AdmissionError as error:
        if row["admitted"]:
            raise
        row.update(terminal="rejected", httpStatus=error.status)
        if error.status in (401, 403):
            raise ProofFailure("Consumer authentication or authorization rejected") from None
        return ""
    except Exception as error:
        row["error"] = type(error).__name__
        raise


def verify_activity(batch, before, after):
    deltas = {m: after[m] - before[m] for m in PROVIDERS}
    batch["promptTokens"] = deltas
    rows = batch["turns"]
    expected = {r["model"] for r in rows if r.get("workerIdSha256")}
    batch["interference"] = any(delta < 0 or (m not in expected and delta > 0) for m, delta in deltas.items())
    batch["verifiedWork"] = (not batch["interference"] and
                             all(r.get("workerIdSha256") and r.get("provider") and
                                 deltas[r["model"]] > 0 for r in rows))
    if len(rows) > 1:
        batch["overlap"] = "observed" if batch["peakProcessing"] >= 2 else "not_observed"


def distribution(values):
    values = sorted(v for v in values if v is not None)
    return ({"n": len(values), "p50": values[math.ceil(.5 * len(values))-1],
             "p95": values[math.ceil(.95 * len(values))-1], "max": values[-1]} if values else {"n": 0})


def summarize(batches):
    result = {}
    for series in ("short", "long"):
        result[series] = {}
        for model in PROVIDERS:
            rows = [r for b in batches if b["case"] == series for r in b["turns"] if r["model"] == model]
            admitted = [r for r in rows if r.get("admitted")]
            bound = sum(bool(r.get("workerIdSha256")) for r in admitted)
            complete = sum(bool(r.get("receiptVerified")) for r in admitted)
            failures = Counter()
            for r in rows:
                if not r.get("receiptVerified"):
                    last = ("data" if r.get("bytes") else next(reversed(r.get("stages", {})), "no_trace"))
                    failures[last + "/" + r.get("terminal", "unknown")] += 1
            result[series][model] = dict(requests=len(rows), admitted=len(admitted), bound=bound,
                complete=complete, failures=failures, admissionRate=len(admitted)/len(rows) if rows else None,
                bindingRate=bound/len(admitted) if admitted else None,
                completionRate=complete/len(admitted) if admitted else None,
                **{k: distribution(r.get(k) for r in rows) for k in ("bindingMillis", "firstDataMillis", "elapsedMillis")})
    return result


def run(args, client, sample, evidence):
    initial = evidence["installation"] = snapshot(args)
    fleet = initial["host"]["models"]
    catalog = client.models()
    require(catalog.enabled and set(catalog.models) == set(PROVIDERS), "Model catalog mismatch")
    batches = evidence["batches"]
    problems = evidence["pending"]

    def batch(case, order, prompt=SHORT, *, cancel=False, history=()):
        before = idle(sample)
        record = dict(case=case, turns=[dict(model=m) for m in order], peakProcessing=0)
        batches.append(record)
        inputs = [list(history) + [dict(role="user", content=f"{uuid4().hex[:12]} {LONG if cancel and i == 0 else prompt}")]
                  for i in range(len(order))]
        with ThreadPoolExecutor(max_workers=len(order)) as pool:
            futures = [pool.submit(measure, client, fleet, row, inputs[i], cancel and i == 0)
                       for i, row in enumerate(record["turns"])]
            if len(order) > 1:
                while not all(f.done() for f in futures):
                    active = sum(reading[1] for reading in sample().values())
                    record["peakProcessing"] = max(record["peakProcessing"], active)
                    time.sleep(.05)
            texts = [future.result() for future in futures]
        after = idle(sample)
        record["idleAfter"] = True
        verify_activity(record, before, after)
        if not record["verifiedWork"]:
            problems.append(f"{case}:unverified")
        first = record["turns"][0]
        if cancel:
            if first.get("stopRequested"):
                record["batchIdleAfterStopMillis"] = round(1000 * (time.monotonic() - first.pop("_stopAt")))
            if first["terminal"] != "cancelled" or not first["stopRequested"] or not first.get("bytes"):
                problems.append(f"{case}:cancel_not_observed")
            if len(order) > 1 and record["turns"][1]["terminal"] != "complete":
                problems.append(f"{case}:peer_incomplete")
        if case in ("followUp", "afterStop") and not first.get("receiptVerified"):
            problems.append(f"{case}:incomplete")
        if first.get("receiptVerified"):
            return inputs[0] + [dict(role="assistant", content=texts[0])]
        return []

    for model in (A, B):
        batch("initial", [model])
    if args.smoke:
        return
    for case, delay, order in (("smallFirst", 65, [A, B, A, B]), ("largeFirst", 65, [B, A, B, A]),
                               ("longIdle", 300, [A, B, A, B])):
        print("Starting", case, flush=True)
        before = snapshot(args)
        quiet = idle(sample)
        started = time.monotonic()
        time.sleep(delay)
        elapsed = round((time.monotonic() - started) * 1000)
        unchanged = idle(sample) == quiet
        after = snapshot(args)
        observation = dict(case=case, idleMillis=elapsed, quiet=unchanged,
                           sameProcess=before["host"]["pid"] == after["host"]["pid"],
                           sameSockets=before["host"]["socketCount"] == after["host"]["socketCount"] == 3 and
                           before["host"]["socketDigest"] == after["host"]["socketDigest"])
        evidence["idle"].append(observation)
        if not unchanged or not observation["sameProcess"] or not observation["sameSockets"]:
            problems.append(f"{case}:idle_unverified")
        require(initial["runtime"] == before["runtime"] == after["runtime"], "Runtime or Worker identity changed")
        for model in order:
            batch(case, [model])

    print("Starting active and idle targets", flush=True)
    until = time.monotonic() + 31
    while time.monotonic() < until:
        batch("active", [A])
    batch("coldPeer", [B])
    batch("shared", [A, A], LONG)
    batch("mixed", [A, B], LONG)
    batch("stopPeer", [A, A], "用中文列举三个城市名称，每行一个。", cancel=True)
    batch("stop", [A], LONG, cancel=True)
    batch("afterStop", [A])
    history = batch("history", [A], "请记住蓝色，只回答好的。")
    if history:
        batch("followUp", [B], "刚才的颜色是什么？", history=history)
    else:
        problems.append("history:incomplete")
    for series, count, prompt in (("short", 20, SHORT), ("long", 3, LONG)):
        print("Starting", series, flush=True)
        for _ in range(count):
            for model in (A, B):
                batch(series, [model], prompt)
    final = snapshot(args)
    require(initial["runtime"] == final["runtime"] and initial["host"]["pid"] == final["host"]["pid"],
            "Fleet changed during baseline")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--runtime-ssh", required=True)
    parser.add_argument("--host-ssh", required=True)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--smoke", action="store_true", help="Only two initial turns")
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    path = args.output / "summary.json"
    if path.exists():
        parser.error("Use a new output directory for each observation")
    evidence = dict(startedAt=now(), smoke=args.smoke, batches=[], idle=[], pending=[], passed=False)
    try:
        from xa_llm import Client
        client = Client(URL, os.environ.pop("XA_MASS_API_KEY"))
        with metrics_tunnel(args.host_ssh) as sample:
            run(args, client, sample, evidence)
        for model in PROVIDERS:
            if not any(r.get("receiptVerified") and r["model"] == model
                       for b in evidence["batches"] for r in b["turns"]):
                evidence["pending"].append(model + ":no_complete")
        evidence["passed"] = not evidence["pending"]
    except Exception as error:
        evidence["failure"] = str(error) if isinstance(error, ProofFailure) else type(error).__name__
    finally:
        for b in evidence["batches"]:
            for row in b["turns"]:
                row.pop("_stopAt", None)
        evidence["finishedAt"] = now()
        evidence["statistics"] = summarize(evidence["batches"])
        path.write_text(json.dumps(evidence, indent=2) + "\n", encoding="utf-8")
        lines = ["# XA LLM staging", "", f"Passed: {evidence['passed']}", "",
                 "| Series | Model | Sent | Admitted | Bound | Complete | First data ms P50 / P95 |",
                 "|---|---|---:|---:|---:|---:|---:|"]
        for series, by_model in evidence["statistics"].items():
            for model, d in by_model.items():
                first = d["firstDataMillis"]
                lines.append(f"| {series} | {model} | {d['requests']} | {d['admitted']} | {d['bound']} | "
                             f"{d['complete']} | {first.get('p50', '-')} / {first.get('p95', '-')} |")
        (args.output / "summary.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return 0 if evidence["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())
