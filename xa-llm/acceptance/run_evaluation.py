"""Evaluate bounded two-call Messages tasks. External traffic always requires --live."""
import argparse
from contextlib import contextmanager, nullcontext
import json
import os
from pathlib import Path
import re
import secrets
import ssl
import sys
import tempfile
import time
import traceback

import anthropic
import httpx2 as httpx

import coding_host
import coding_project
from archives import Platform
from coding_host import check
from evaluation_report import DEPLOYMENT, FLASH, QWEN, Ledger, digest, initial, publish, utc_hour
from evaluation_stream import StreamObserver, millis, offline_transport, scripted, validate_identity
from evaluation_tasks import Case, CODE, schedule, valid_call

BUILTIN_BASELINE = Path(__file__).with_name("hourly-builtin-workers.json")


@contextmanager
def sdk(origin, key, *, transport=None, ca=None):
    # An inherited API key must not accompany the caller's bearer credential.
    check(not os.getenv("ANTHROPIC_API_KEY"), "Conflicting credentials")
    tls = ssl.create_default_context(cafile=str(ca)) if ca else True
    with httpx.Client(transport=transport, trust_env=False, follow_redirects=False, verify=tls, timeout=76) as http:
        with anthropic.Anthropic(base_url=origin+"/api/v1/llm", auth_token=key, http_client=http,
                                 max_retries=0, timeout=76) as client:
            yield client


def public_workers(report):
    """Only use identities accepted for this staging installation, independent of the offline kit."""
    data = json.loads(DEPLOYMENT.read_text())
    runtime, host = data["runtime"], data["workerHost"]
    check(data["status"] == "passed" and runtime["version"] == "4.29.0"
          and runtime["commit"] == "0abf90e3128a1e86c6e2f7a8e705fdeaeac6dc95"
          and runtime["jarSha256"] == "a3791d1cce524ef7e7911a75dae9becdebb5b496a86022f1bf47720a365f04a9"
          and runtime["personalConsumption"] is True and host["authenticationMode"] == "provider"
          and host["version"] == runtime["version"] and host["commit"] == runtime["commit"]
          and host["jarSha256"] == "151164091884cf758d8b7662e141f4dafcf7a85eebbf6104cc4cde4a35885448",
          "Invalid deployment baseline")
    workers = {}

    def register(model, host_key, provider, ids, count):
        check(isinstance(ids, list) and len(ids) == count, "Wrong Hourly replica count")
        for replica, wid in enumerate(ids, start=1):
            check(isinstance(wid, str) and re.fullmatch("[0-9a-f]{64}", wid) and wid not in workers,
                  "Invalid Hourly identity")
            workers[wid] = dict(model=model, host=host_key, provider=provider, replica=replica)

    for model, provider, count in ((FLASH, "deepseek-direct", 200),
                                   (QWEN[0], "provider-a", 2), (QWEN[1], "provider-b", 1)):
        row = data["hourly"][provider]
        expected_host = "llm-lab-magpie" if model == FLASH else "chat-reference-gcp-clone"
        check(row["model"] == model and row["hostKey"] == expected_host, "Wrong Hourly supply")
        register(model, expected_host, provider, row["workerIdSha256"], count)

    # Managed supply changes independently of the external Hosts.
    builtin = json.loads(BUILTIN_BASELINE.read_text())
    check(builtin["source"] == "staging.xamass.net / chat-workers" and builtin["adapter"] == "system-builtin"
          and builtin["hostKey"] == "runtime-main" and builtin["model"] == FLASH
          and set(builtin["providers"]) == {"deepseek-direct-01", "deepseek-direct-02"},
          "Wrong built-in Hourly supply")
    for provider, ids in builtin["providers"].items():
        register(FLASH, builtin["hostKey"], provider, ids, 100)
    report["expectedDeployment"] = dict(runtime=runtime["version"], commit=runtime["commit"],
                                        host=host["version"], hostJar=host["jarSha256"],
                                        builtInRevision=builtin["revision"], builtInObservedAt=builtin["observedAt"],
                                        workerIdentities=len(workers))
    return workers


@contextmanager
def hourly_credential(http, report):
    """Keep platform access on the control client. Only a single-run key reaches Messages."""
    validate_identity(http.get("me").raise_for_status().json(), http.get("llm/catalog").raise_for_status().json(),
                      {FLASH, *QWEN})
    check(http.get("llm/configuration").status_code == 403, "Unexpected Runtime permission")
    access = http.get("llm/consumption").raise_for_status().json()
    channels = {cid: set(c["models"]) for cid, c in access["channels"].items()}
    check(access["enabled"] is True
          and access["channels"].get("qwen-host", {}).get("models") == dict.fromkeys(QWEN, "Qwen")
          and access["channels"].get("deepseek-direct", {}).get("models") == {FLASH: "DeepSeek"}
          and channels == {"qwen-host": set(QWEN), "deepseek-direct": {FLASH}},
          "Unexpected Hourly group routes")

    name = f"hourly-{report['utcHour']}-{secrets.token_hex(8)}"

    def issued_here():
        return [k for k in http.get("llm/keys").raise_for_status().json() if k["name"] == name]

    def checked(key):
        check(key["name"] == name and key["revision"] == 1 and re.fullmatch(
            r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}", key["keyId"]), "Invalid Hourly key identity")
        return key

    def revoke(key):
        response = http.post(f"llm/keys/{key['keyId']}/revoke", json={"revision": key["revision"]})
        check(response.status_code == 204 and not issued_here(), "Hourly revocation unconfirmed")
        report["personalKey"] = "revoked"

    key = None
    report["personalKey"] = "unconfirmed"
    try:
        # Never retry issuance. If the response is lost, reconcile only this run's unique name.
        issued = http.post("llm/keys", json={
            "name": name, "authorization": access["authorization"],
            "assignments": {"Qwen": "qwen-host", "DeepSeek": "deepseek-direct"},
        }).raise_for_status().json()
        key = checked(issued["key"])
        check(re.fullmatch(r"xllm_[A-Za-z0-9_-]{43}", issued["token"]),
              "Invalid Hourly key")
        yield issued["token"]
    finally:
        if key is None:
            candidates = issued_here()
            check(len(candidates) <= 1, "Ambiguous Hourly issuance")
            if candidates:
                revoke(checked(candidates[0]))
        else:
            revoke(key)


@contextmanager
def target(args, cases, work, report, ledger, rows, marker):
    if args.mode == "hourly":
        workers = public_workers(report)
        origin = "https://staging.xamass.net"
        login = os.environ.pop("XA_LLM_HOURLY_KEY")
        with httpx.Client(base_url=origin + "/api/v1/", headers={"Authorization": "Bearer "+login},
                          timeout=15, trust_env=False, follow_redirects=False) as http:
            with hourly_credential(http, report) as token, sdk(origin, token) as client:
                yield StreamObserver(client, workers, ledger, rows), None
    elif not args.release_dir:
        workers = {digest("fixture"): dict(model=FLASH, host="fixture", provider="fixture", replica=1)}
        with sdk("https://example.invalid", "fixture", transport=offline_transport(cases)) as client:
            yield StreamObserver(client, workers, ledger, rows, simulated=True), None
    else:
        from run_coding_task import release, supply, pause, wait_due
        from run_provider_proof import deployed_application
        evidence = report["isolation"] = dict(redis={})
        runtime, args.gateway_fixture, kit = release(args.release_dir, work, evidence, platform=Platform)
        args.case = "deepseek-tools"
        args.model_targets = [(FLASH, 2)]
        token = secrets.token_hex(24)
        markers = dict(synthetic=marker, fixtureCredential=token)
        with deployed_application(args, work, markers, evidence, runtime) as (_, run, gate, supplier, _):
            with supply(args, gate, run, supplier, kit, evidence, token, flash_only=True,
                        fixture=scripted(cases)) as registered:
                workers = {digest(w): dict(model=FLASH, host=coding_host.HOST, **ident)
                           for w, ident in registered.items()}

                @contextmanager
                def route(arm, first):
                    disabled, = [w for w in registered if (digest(w) == first) == (arm == "cross")]
                    try:
                        with pause(run, registered, disabled):
                            yield
                    finally:
                        wait_due(run, list(registered))

                with sdk(f"https://localhost:{gate.config.https_port}", run.consumer_key, ca=gate.ca_file) as client:
                    yield StreamObserver(client, workers, ledger, rows, log=work / "server.log"), route
        check(all(k.encode() not in (work / "server.log").read_bytes() for k in (run.consumer_key, supplier, marker)),
              "Private data in log")


def execute(case, task, turn, observer, route, container):
    first = task.get("firstWorker")
    controlled = turn == 2 and case.arm != "natural" and route
    started = time.monotonic()
    with route(case.arm, first) if controlled else nullcontext():
        if controlled:
            task["prepareRouteMillis"] = millis(started)
        message = observer.call(task["id"], turn, FLASH, case.messages, case.tools)
    row = observer.executions[-1]
    if row.get("workerIdSha256"):
        if turn == 1:
            task["firstWorker"] = row["workerIdSha256"]
        else:
            row["relation"] = "same" if row["workerIdSha256"] == first else "cross"
            task["relation"] = row["relation"]
            if controlled and row["relation"] != case.arm:
                row["terminal"] = "evidence_invalid"
                raise ValueError("Incorrect controlled assignment")
    if message is None:
        task["outcome"] = row["terminal"]
        return
    calls = [b for b in message.content if b.type == "tool_use"]
    ok = (message.stop_reason == "tool_use" and row.get("toolInputVerified", False)
          and valid_call(calls, case.tools[turn-1]))
    if ok:
        args = calls[0].input
        ok = args["case_id"] == case.identifier if turn == 1 else args["report_id"] == case.ticket
    row["validTool"] = ok
    if not ok:
        task["outcome"] = "invalid_tool_call"
    elif turn == 1:
        case.messages.extend([dict(role="assistant", content=message.content), dict(role="user", content=[
            dict(type="tool_result", tool_use_id=calls[0].id, content=json.dumps(case.result))])])
        task["outcome"] = "awaiting_result"
    else:
        task["verification"] = case.verdict(container, args)
        task["outcome"] = ("passed" if task["verification"] == "passed"
                           else "test_failed" if case.family == "coding" else "incorrect_answer")


def evaluate(args, report, rows, ledger, work, hour):
    experiment = args.mode == "experiment" or bool(args.release_dir)
    marker = secrets.token_hex(10)
    cases = {}
    for i, (name, seed, arm) in enumerate(schedule(experiment, hour)):
        identifier = f"{marker}-{i:02d}"
        case = cases[identifier] = Case(name, seed, arm, identifier)
        report["tasks"].append(dict(id=f"T{i+1:02d}", name=name, arm=arm, seed=seed,
                                    family="coding" if name in CODE else "reconciliation", outcome="not_run"))
    with coding_project.container(coding_project.IMAGE, "sleep", "3400") as container:
        report["stage"] = "fixtures"
        for case in cases.values():
            case.prepare(container)
        report["stage"] = "access"
        with target(args, cases, work, report, ledger, rows, marker) as (observer, route):
            if args.mode == "hourly":
                report["stage"] = "reference"
                for model in QWEN:
                    observer.call(model, 1, model, [dict(role="user", content="请只回答一个字：好。")])
            report["stage"] = "tasks"
            pairs = list(zip(cases.values(), report["tasks"]))
            # Controlled trials are sequential. Hourly alternates two independent histories.
            width = 1 if experiment else 2
            for i in range(0, len(pairs), width):
                group = pairs[i:i+width]
                for turn in (1, 2):
                    for case, task in group if turn == 1 else reversed(group):
                        if turn == 2 and task["outcome"] != "awaiting_result":
                            continue
                        try:
                            execute(case, task, turn, observer, route, container)
                        except Exception:
                            task["outcome"] = ("evidence_invalid" if rows and rows[-1]["terminal"] == "evidence_invalid"
                                               else "evaluation_error")
                            raise
            report["stage"] = "cleanup"
    if args.mode == "controlled":
        check(all(t["outcome"] == "passed" for t in report["tasks"]), "Fixture regression")
    report.update(runStatus="completed", stage="complete", evidenceStatus=(
        "partial" if any(r["terminal"] != "complete" for r in rows) else "complete"))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mode", choices=["controlled", "experiment", "hourly"], required=True)
    parser.add_argument("--release-dir", type=Path)
    parser.add_argument("--host-ssh")
    parser.add_argument("--budget-ledger", type=Path)
    parser.add_argument("--live", action="store_true")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    os.umask(0o077)
    args.output.mkdir(parents=True, exist_ok=False)
    report, rows = initial(args.mode), []
    ledger = None
    try:
        hour = utc_hour()
        report["utcHour"] = hour
        with tempfile.TemporaryDirectory(prefix="xa-eval-") as tmp:
            work = Path(tmp)
            path = work / "ledger"
            check(args.live == (args.mode != "controlled"), "Invalid live flag")
            if args.mode == "experiment":
                check(args.host_ssh and not args.host_ssh.startswith("-") and not os.environ.get("CI")
                      and args.release_dir and args.budget_ledger, "Manual experiment only")
                path = args.budget_ledger
            if args.mode == "hourly":
                check(os.getenv("GITHUB_REF") == "refs/heads/main" and os.getenv("GITHUB_RUN_ATTEMPT") == "1"
                      and os.getenv("RESERVED_UTC_HOUR") == str(hour) and not args.release_dir, "No hourly reservation")
            ledger = Ledger(path, args.mode, hour)
            evaluate(args, report, rows, ledger, work, hour)
    except Exception as exc:
        report["error"] = type(exc).__name__
        for t in report["tasks"]:
            if t["outcome"] == "awaiting_result":
                t["outcome"] = "evaluation_error"
        # Do not print exception text, HTTP bodies, stack locals or private paths.
        print([(Path(f.filename).name, f.name, f.lineno) for f in traceback.extract_tb(exc.__traceback__)[-6:]])
    finally:
        if ledger:
            report["budget"] = ledger.summary()
        publish(args.output, report, rows)
    print(report["mode"], report["stage"], report["taskOutcome"])
    return int(report["runStatus"] != "completed")


if __name__ == "__main__":
    sys.exit(main())
