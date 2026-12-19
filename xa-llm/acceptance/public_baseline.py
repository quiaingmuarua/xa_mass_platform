"""Manual staging workload. Run from a trusted operator machine with a temporary consumer key."""
import argparse
from collections import Counter
from typing import NamedTuple
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from datetime import datetime, timezone
import hashlib
import http.client
import urllib.request
import anthropic
from sdk_evidence import client as sdk_client, measure as sdk_measure
import json
import math
import os
from pathlib import Path
import subprocess
import zipfile
import sys
import time
from uuid import uuid4

from run_provider_proof import (MODEL as A, LARGE_MODEL as B, ProofFailure,
                                free_port, parse_metrics, require)

URL = "https://staging.xamass.net"
PROVIDERS = {A: "provider-a", B: "provider-b"}
class External(NamedTuple):
    actual: str
    upstream_request: str
    upstream_response: str


EXTERNAL = {
    "google-free": External("gemini-3.1-flash-lite", "google/models/gemini-3.1-flash-lite",
                            "google/models/gemini-3.1-flash-lite"),
    "github-copilot": External("claude-haiku-4.5", "copilot/claude-haiku-4.5", "copilot/claude-haiku-4.5"),
}
SSH = ["ssh", "-oBatchMode=yes", "-oStrictHostKeyChecking=yes", "-oConnectTimeout=10"]
SHORT = "请只回答一个字：好。"
LONG = "请用中文逐行列出一百个城市，每行包含一个城市的详细特色，持续输出。"


def now():
    return datetime.now(timezone.utc).isoformat()


def digest(value):
    return hashlib.sha256(value.encode()).hexdigest()


def observe(target, role):
    data = subprocess.run([*SSH, "--", target, "python3", "-B", "-", role],
                          input=Path(__file__).with_name("staging_observer.py").read_bytes(),
                          capture_output=True, timeout=60, check=True)
    return json.loads(data.stdout)


def deployment_options(parser):
    parser.add_argument("--runtime-zip", type=Path)
    parser.add_argument("--runtime-commit")
    parser.add_argument("--runtime-sha256")
    parser.add_argument("--host-zip", type=Path)
    parser.add_argument("--direct", action="append", choices=("deepseek-direct", "opencode-go-direct"),
                        help="Expected supply only. Does not authorize inference.")


def release_pair(args):
    from archives import digest as file_digest
    from coding_host import COMMIT, HOST_JAR, ZIP_SHA
    import re
    require(args.runtime_zip and args.host_zip and re.fullmatch("[a-f0-9]{40}", args.runtime_commit or ""),
            "Provide verified release archives and commit")
    host_hash = ZIP_SHA["llm-worker-host"]
    require(file_digest(args.host_zip) == host_hash and file_digest(args.runtime_zip) == args.runtime_sha256,
            "Unverified archive")
    with zipfile.ZipFile(args.runtime_zip) as z:
        root = "xa-mass-server-runtime-4.23.0/"
        manifest = json.loads(z.read(root + "manifest.json"))
        require(manifest["version"] == "4.23.0" and manifest["gitCommit"] == args.runtime_commit,
                "Unexpected Runtime manifest")
        with z.open(root + manifest["serverJar"]) as jar:
            server_hash = hashlib.file_digest(jar, "sha256").hexdigest()
    return dict(runtime=dict(commit=args.runtime_commit, version="4.23.0", archiveSha256=args.runtime_sha256,
                             jarSha256=server_hash),
                host=dict(commit=COMMIT, version="4.22.0", jarSha256=HOST_JAR), hostArchiveSha256=host_hash)


def snapshot(args):
    runtime = observe(args.runtime_ssh, "runtime")
    host = observe(args.host_ssh, "host")
    require(Counter(tuple(ids) for ids in host["models"].values()) == Counter({(A,): 2, (B,): 1}), "Unexpected Host topology")
    result = {"runtime": runtime, "host": host}
    if args.lab_ssh:
        result["lab"] = observe(args.lab_ssh, "lab")
    pair = getattr(args, "pair", None)
    if runtime["version"] == "4.23.0":
        require(pair and args.lab_ssh, "Mixed release needs pinned archives and both Hosts")
    verify_fleet(runtime, host, result.get("lab"), pair, getattr(args, "direct", None))
    if pair:
        result["hostArchiveSha256"] = pair["hostArchiveSha256"]
    return result


def verify_fleet(runtime, host, lab, pair=None, direct=None):
    from coding_host import SUPPLY, MODELS
    other = {p: (m.actual, 1) for p, m in EXTERNAL.items()}
    if pair:
        require(all(runtime.get(k) == v for k, v in pair["runtime"].items()), "Runtime differs from release")
    for name in direct or ():
        require(pair and lab, "Direct resources require the tested release pair")
        case, count, *_ = SUPPLY[name]
        other[name] = (MODELS[case], count)
    expected = {}
    coordinates = set()
    for machine, providers in [(host, {"provider-a": (A, 2), "provider-b": (B, 1)}),
                               (lab, other)]:
        if machine is None:
            continue
        require((all(machine.get(k) == v for k, v in pair["host"].items()) if pair else
                 all(machine[k] == runtime[k] for k in ("commit", "version"))) and
                machine["jarSha256"] == host["jarSha256"], "Different deployed builds")
        require(set(machine["sources"]) == set(machine["models"]), "Incomplete Host snapshot")
        names = {s[0] for s in machine["sources"].values()}
        require(len(names) == 1 and all(names), "Invalid Host name")
        name, = names
        require((name == "llm-lab-magpie") == (machine is lab), "Unexpected resource machine")
        for worker, source in machine["sources"].items():
            _, provider, ordinal = source
            require(worker not in expected and tuple(source) not in coordinates, "Duplicate Worker or coordinate")
            require(provider in providers and 1 <= ordinal <= providers[provider][1] and
                    machine["models"][worker] == [providers[provider][0]], "Unexpected capability")
            coordinates.add(tuple(source))
            expected[worker] = source
        require(len(machine["sources"]) == sum(n for _, n in providers.values()), "Missing replica")
    models = {**host["models"], **(lab["models"] if lab else {})}
    require(runtime["sources"] == expected and runtime["models"] == models,
            "Missing verified routes or mismatched properties")


def external_turns(args, client, evidence):
    # Reserve an attempt on disk before each call, including an unknown submission outcome.
    lab = snapshot(args)["lab"]
    evidence["lab"] = lab
    rows = evidence["external"] = []
    for provider in args.external:
        expected = EXTERNAL[provider]
        model = expected.actual
        eligible = {wid for wid, ids in lab["models"].items() if model in ids}
        require(len(eligible) == 1, "Unexpected external supply")
        # This SDK observer cannot see the outbound request. Keep expectations separate from evidence.
        row = dict(provider=provider, model=model, maxTokens=64, observedAt=now(), terminal="unknown",
                   expectedActualModel=model, expectedUpstreamRequestModel=expected.upstream_request,
                   expectedUpstreamResponseModel=expected.upstream_response, upstreamRequestModel=None)
        rows.append(row)
        with (args.output / (provider + ".submitted")).open("x") as marker:
            marker.write(row["observedAt"])
        try:
            response = sdk_measure(client, model, [{"role": "user", "content": "What is 2 + 3 in Python? Reply with just the number."}],
                                   eligible, worker_key=digest, max_tokens=64, observe_model=True,
                                   failures=("deadline", "execution", "upstream_failed"))
        except (anthropic.APIError, OSError) as exc:
            row.update(error=type(exc).__name__, httpStatus=getattr(exc, "status_code", None))
            evidence["pending"].append(provider + ":external_error")
            continue
        row.update({k: response.get(k) for k in ("responseModel", "httpStatus", "firstDataMillis",
                   "elapsedMillis", "inputTokens", "outputTokens", "stopReason", "messageId")})
        row["terminal"] = response["outcome"]
        if response["workerId"]:
            row["workerIdSha256"] = digest(response["workerId"])
        if row["terminal"] != "complete" or row["responseModel"] != expected.upstream_response:
            evidence["pending"].append(provider + ":unconfirmed")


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


def measure(client, models, row, messages, stop):
    row.update(observedAt=now(), stopRequested=False, admitted=False)
    text = []
    def close():
        row.update(stopRequested=True, _stopAt=time.monotonic())
        return True
    try:
        model = row["model"]
        result = sdk_measure(client, model, messages, {w for w, m in models.items() if model in m},
                             worker_key=digest, stop=close if stop else None, on_text=text.append,
                             failures=("deadline", "execution", "upstream_failed"), max_tokens=1024)
        worker = result["workerId"]
        row.update(admitted=True, workerIdSha256=digest(worker) if worker else None,
                   terminal=result.get("reason", result["outcome"]), httpStatus=result["httpStatus"],
                   responseMillis=result["responseMillis"], firstDataMillis=result["firstDataMillis"],
                   elapsedMillis=result["elapsedMillis"], chunks=result["chunks"], bytes=result["bytes"],
                   complete=result["outcome"] == "complete")
        return "".join(text)
    except anthropic.APIStatusError as error:
        row.update(terminal="rejected", httpStatus=error.status_code)
        if error.status_code in (401, 403):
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
                             all(r.get("workerIdSha256")  and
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
            complete = sum(bool(r.get("complete")) for r in admitted)
            failures = Counter()
            for r in rows:
                if not r.get("complete"):
                    last = ("data" if r.get("bytes") else "admitted" if r.get("admitted") else "no_admission")
                    failures[last + "/" + r.get("terminal", "unknown")] += 1
            result[series][model] = dict(requests=len(rows), admitted=len(admitted), bound=bound,
                complete=complete, failures=failures, admissionRate=len(admitted)/len(rows) if rows else None,
                bindingRate=bound/len(admitted) if admitted else None,
                completionRate=complete/len(admitted) if admitted else None,
                **{k: distribution(r.get(k) for r in rows) for k in ("responseMillis", "firstDataMillis", "elapsedMillis")})
    return result


def run(args, client, sample, evidence):
    initial = evidence["installation"] = snapshot(args)
    fleet = initial["host"]["models"]
    with urllib.request.urlopen(urllib.request.Request(URL + "/api/v1/llm/catalog",
            headers={"Authorization": "Bearer " + client.auth_token}), timeout=10) as response:
        catalog = json.load(response)
    require(catalog["enabled"] and set(PROVIDERS).issubset(catalog["models"]), "Model catalog mismatch")
    if args.lab_ssh:
        require(set(catalog["models"]) == {m for ids in initial["runtime"]["models"].values() for m in ids} and
                catalog["defaultModel"] == A, "Unexpected mixed deployment catalog")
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
            if first["terminal"] != "closed" or not first["stopRequested"] or not first.get("bytes"):
                problems.append(f"{case}:cancel_not_observed")
            if len(order) > 1 and record["turns"][1]["terminal"] != "complete":
                problems.append(f"{case}:peer_incomplete")
        if (case in ("followUp", "afterStop", "immediatePeer") or case.startswith("reuseGap")) and not first.get("complete"):
            problems.append(f"{case}:incomplete")
        if first.get("complete"):
            return inputs[0] + [dict(role="assistant", content=texts[0])]
        return []

    for model in (A, B):
        batch("initial", [model])
    if args.smoke:
        return
    for gap in (5.5, 6.5, 8, 11):
        time.sleep(gap)
        batch(f"reuseGap{gap}", [B])
        batch("immediatePeer", [B])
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
    parser.add_argument("--lab-ssh", help="Second, independently installed Basic Host")
    parser.add_argument("--external", action="append", choices=tuple(EXTERNAL),
                        help="Only one authorized short stream per named Provider. Skips Qwen workload.")
    deployment_options(parser)
    args = parser.parse_args()
    args.pair = release_pair(args) if args.runtime_zip else None
    if args.external and (args.smoke or not args.lab_ssh or len(args.external) != len(set(args.external))):
        parser.error("Name each external provider once, with --lab-ssh and without --smoke")
    args.output.mkdir(parents=True, exist_ok=True)
    path = args.output / "summary.json"
    if path.exists():
        parser.error("Use a new output directory for each observation")
    evidence = dict(startedAt=now(), smoke=args.smoke, batches=[], idle=[], pending=[], passed=False)
    try:
        with sdk_client(URL, os.environ.pop("XA_MASS_API_KEY")) as client:
            if args.external:
                external_turns(args, client, evidence)
            else:
                with metrics_tunnel(args.host_ssh) as sample:
                    run(args, client, sample, evidence)
        for model in ([] if args.external else PROVIDERS):
            if not any(r.get("complete") and r["model"] == model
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
