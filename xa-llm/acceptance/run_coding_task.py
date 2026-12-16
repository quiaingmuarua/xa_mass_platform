"""Manual, budgeted direct-provider workload against isolated XA Mass binaries."""
import argparse
import base64
from contextlib import contextmanager, ExitStack
from hashlib import sha256
import json
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import sys
import tempfile

import anthropic
import archives
import coding_host as host
import coding_project as task
from coding_budget import admission, Budget
from coding_host import check
from messages_proof import upstream
from run_provider_proof import deployed_application


def release(directory, work, evidence, *, platform=host):
    pins = {**platform.ZIP_SHA, "llm-worker-host": host.ZIP_SHA["llm-worker-host"]}
    for component, expected in pins.items():
        product = host if component == "llm-worker-host" else platform
        name = f"xa-mass-{component}-{product.VERSION}"
        archive = directory / (name + ".zip")
        check(archives.digest(archive) == expected and
              (directory / (name + ".zip.sha256")).read_text().strip() == expected + "  " + archive.name,
              "Unverified release file")
        root = archives.unpack(archive, name, work / component)
        meta = archives.read(root / "manifest.json")
        check((meta["version"], meta["gitCommit"]) == (product.VERSION, product.COMMIT), "Unverified manifest")
        if component == "server-runtime":
            jar = root / meta["serverJar"]
            check(meta["schemaVersion"] == 6 and archives.digest(jar) == platform.RUNTIME_JAR, "Server JAR differs")
            runtime = root, jar, dict(version=platform.VERSION, gitCommit=platform.COMMIT,
                                      archiveSha256=expected, serverJarSha256=platform.RUNTIME_JAR)
        elif component == "worker-sdk":
            gateway = root / "examples/independent-runtime"
            check(meta["schemaVersion"] == 2 and (gateway / "staging_ingress/gateway.py").is_file(), "SDK fixture")
        else:
            check(meta["schemaVersion"] == 2 and
                  archives.digest(root / "llm-worker.jar") == meta["sha256"]["llm-worker.jar"] == host.HOST_JAR,
                  "Host JAR differs")
            kit = archive
    evidence.update(release=platform.VERSION, commit=platform.COMMIT, archives=pins, hostJarSha256=host.HOST_JAR,
                    serverJarSha256=platform.RUNTIME_JAR, sdk=anthropic.__version__)
    return runtime, gateway, kit


def controlled(send, body):
    """Use the real clients and supply only deterministic upstream decisions."""
    def use(name, args, i):
        send("content_block_start", index=0, content_block=dict(type="tool_use", id=f"tool_{i}", name=name, input={}))
        encoded = json.dumps(args)
        for fragment in (encoded[:6], encoded[6:]):
            send("content_block_delta", index=0, delta=dict(type="input_json_delta", partial_json=fragment))
        return True
    if body["model"] == host.MODELS["deepseek-tools"]:
        if len(body["messages"]) == 1:
            return use("read_test_failure", {"test_id": "test_exact"}, 1)
        assistant, user = body["messages"][-2:]
        result = user["content"][0]
        check(result["tool_use_id"] == assistant["content"][0]["id"] == "tool_1", "Lost tool history")
        report = json.loads(result["content"])
        text = "Exact multiples: {report_id} expected {expected} actual {actual}.".format(**report)
    else:
        replies = [b for m in body["messages"] if isinstance(m["content"], list)
                   for b in m["content"] if b.get("type") == "tool_result"]
        if len(replies) < 2:
            return use("Read", dict(file_path="/task/" + ("test_pagination.py" if replies else "pagination.py")),
                       len(replies) + 1)
        if len(replies) == 2:
            return use("Edit", dict(file_path="/task/pagination.py", old_string="total // page_size + 1",
                                    new_string="(total + page_size - 1) // page_size"), 3)
        text = "Updated integer ceiling division."
    send("content_block_start", index=0, content_block=dict(type="text", text=""))
    send("content_block_delta", index=0, delta=dict(type="text_delta", text=text))
    return False


def verify_workers(rows, run, flash_only=False, *, pi=False):
    expected = {(p, i): [host.MODELS[c]] for p, (c, n, *_) in host.SUPPLY.items()
                if (not flash_only or c == "deepseek-tools") and (not pi or c == "claude-code")
                for i in range(1, n + 1)}
    check(len(rows) == len(expected) and {(r["provider"], r["ordinal"]): r["models"] for r in rows} == expected,
          "Wrong coordinates")
    workers = {r["workerId"]: r for r in rows}
    check(len(workers) == len(expected), "Duplicate worker IDs")

    def ready():
        runtime = {r["workerId"]: r["workerProperties"] for r in run.workers("chat-workers")}
        if set(runtime) != set(workers) or not run.network_connected(list(workers)):
            return False
        for wid, r in workers.items():
            p = runtime[wid]
            if (p.get("llm.hostKey") != host.HOST or p.get("llm.providerId") != r["provider"]
                    or p.get("llm.replica") != str(r["ordinal"]) or json.loads(p.get("chat.models", "[]")) != r["models"]):
                return False
        return True
    run.wait_for(ready, 30, "verified Worker capabilities")
    return workers


SCHEDULING = "/api/v1/runtime-view/worker-groups/chat-workers/workers:scheduling-observe"


def wait_due(run, ids):
    def ready():
        states = run.management.http(run.url, SCHEDULING, ids)["statesByWorkerId"]
        return all(states.get(w) == "hot-score-overdue" for w in ids)
    run.wait_for(ready, 35, "eligible replicas")


@contextmanager
def pause(run, eligible, first):
    check(first in eligible and len(eligible) == 2, "Unexpected first Worker")
    path = "/api/v1/worker-groups/chat-workers/workers/" + first
    run.management.http(run.url, path + ":pause-scheduling", {})
    try:
        wait_due(run, [w for w in eligible if w != first])
        yield
    finally:
        run.management.http(run.url, path + ":resume-scheduling", {})


@contextmanager
def supply(args, gate, run, supplier, kit, evidence, key, *, flash_only=False, fixture=controlled):
    import select
    port = gate.config.https_port
    data = dict(case=args.case, port=port, ca=gate.ca_file.read_text(), supplier=supplier, flashOnly=flash_only,
                archive=base64.b64encode(kit.read_bytes()).decode())
    candidate = bool(getattr(args, "source_dir", None))
    pi = candidate and args.case == "claude-code"
    if candidate:
        check(pi or flash_only, "Candidate Host requires a single authorized Provider")
        data.update(pi=pi, candidateJar=evidence["hostJarSha256"])
    with ExitStack() as stack:
        if args.live:
            ssh = shutil.which("ssh.exe") or "ssh"
            cmd = [ssh, "-T", "-oBatchMode=yes", "-oStrictHostKeyChecking=yes", "-oUpdateHostKeys=no",
                   "-oConnectTimeout=15", "-oForwardAgent=no", "-oExitOnForwardFailure=yes",
                   "-oServerAliveInterval=15", "-oServerAliveCountMax=3",
                   "-R", f"127.0.0.1:{port}:127.0.0.1:{port}", args.host_ssh,
                   """runuser -u xa-mass-llm -- python3 -B -u -c 'import sys;exec(sys.stdin.readline())'"""]
        else:
            endpoint, _ = stack.enter_context(upstream(gate, key, None, coding=fixture))
            data.update(fixture=endpoint, fixtureKey=key)
            cmd = [sys.executable, "-B", "-u", str(Path(host.__file__).resolve()), "--fixture"]
        bootstrap = "exec(" + repr(Path(host.__file__).read_text()) + ")\n" if args.live else ""
        process = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        ids = []
        try:
            process.stdin.write((bootstrap + json.dumps(data) + "\n").encode())
            process.stdin.flush()
            check(select.select([process.stdout], [], [], 120)[0], "Temporary Host startup timeout")
            reply = json.loads(process.stdout.readline())
            check("replicas" in reply, "Temporary Host preflight or registration failed")
            workers = verify_workers(reply["replicas"], run, flash_only, pi=pi)
            ids = list(workers)
            wait_due(run, ids)
            evidence["workers"] = {sha256(k.encode()).hexdigest(): {a: b for a, b in r.items() if a != "workerId"}
                                   for k, r in workers.items()}
            yield {w: dict(provider=r["provider"], replica=r["ordinal"]) for w, r in workers.items()
                   if host.MODELS[args.case] in r["models"]}
            verify_workers(reply["replicas"], run, flash_only, pi=pi)
        finally:
            process.stdin.close()
            try:
                status = process.wait(timeout=32)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
                raise
            tail = [json.loads(line) for line in process.stdout]
            process.stdout.close()
            evidence["temporaryHostRemoved"] = any(r.get("removed") for r in tail)
            check(evidence["temporaryHostRemoved"] and status == 0, "Verify temporary Host exit")
            run.wait_for(lambda: all(not run.network_connected([i]) for i in ids), 25, "temporary route removal")
            evidence["routesRemoved"] = True


def run(args, work, evidence, project, executions, budget_info):
    project_dir = work / "coding-task"
    if args.source_dir:
        import pi_workload
        from capacity.source import verify
        commit = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=Path(__file__).parent, text=True).strip()
        runtime, inputs = verify(args.source_dir, work, commit)
        args.gateway_fixture = args.source_dir / "gateway"
        kit = args.source_dir / "host/llm-worker.jar"
        evidence.update(inputs=inputs, hostJarSha256=inputs["hostJarSha256"], commit=commit, sdk=anthropic.__version__)
        args.long_context = True
        args.coding = [host.MODELS[args.case]]
        args.provider_affinity = True
        records = pi_workload.prepare(args.pi_archive, args.pi_node_modules, project_dir, project)
    else:
        runtime, args.gateway_fixture, kit = release(args.release_dir, work, evidence)
    if not (args.live or args.controlled or args.staging):
        evidence.update(stage="offline", passed=True)
        return

    if args.live:
        check(not (args.budget / (args.case + ".jsonl")).exists(), "This run is already sealed")
    if not args.source_dir:
        task.project(project_dir)
        before, failure = task.test_project(project_dir)
        check(not before["public"] and not before["hidden"] and failure["actual"] != failure["expected"], "Missing bug")
        project["before"] = before
    marker, token = secrets.token_hex(12), secrets.token_hex(24)
    args.model_targets = [(host.MODELS[c], n) for c, n, *_ in host.SUPPLY.values() if not args.source_dir or c == args.case]
    markers = {"input": marker, "fixtureCredential": token}
    with deployed_application(args, work, markers, evidence, runtime) as (_, run, gate, supplier, _):
        with supply(args, gate, run, supplier, kit, evidence, token) as workers:
            evidence["stage"] = args.case
            budget = Budget(args.budget if args.live else work / "control", args.case, pi=bool(args.source_dir))
            bridge = work / "bridge" if args.case == "claude-code" else None
            try:
                with admission(gate, run.consumer_key, budget, workers, work / "server.log", bridge) as base:
                    if args.source_dir:
                        pi_workload.code(args, project_dir, records, bridge, run.consumer_key, marker, budget, project)
                    elif bridge:
                        task.claude(args.claude, project_dir, bridge, run.consumer_key, marker, budget, project)
                    else:
                        task.deepseek(base, run.consumer_key, failure, marker, lambda w: pause(run, workers, w), project)
            finally:
                budget_info.update(budget.summary())
                executions.extend(budget.rows)
            check(not budget.rejected and executions and all(t["terminal"] == "complete" and t["receiptVerified"]
                  and t["messageStop"] for t in executions), "Unverified execution")
            check(len({r["messageId"] for r in executions}) == len(executions), "Reused message ID")
    log = (work / "server.log").read_bytes()
    check(all(s.encode() not in log for s in (marker, token, run.consumer_key, supplier)), "Sensitive Runtime log")
    evidence.update(stage="complete", passed=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    from public_baseline import deployment_options
    deployment_options(parser)
    inputs = parser.add_mutually_exclusive_group()
    inputs.add_argument("--release-dir", type=Path)
    inputs.add_argument("--source-dir", type=Path, help="Verified source candidate for the isolated Pi workload")
    parser.add_argument("--pi-archive", type=Path)
    parser.add_argument("--pi-node-modules", type=Path)
    parser.add_argument("--lab-ssh")
    parser.add_argument("--runtime-ssh")
    parser.add_argument("--host-ssh")
    parser.add_argument("--case", choices=list(host.MODELS), required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--claude", type=Path, help="Official 2.1.346 Linux x64 musl binary")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--live", action="store_true")
    mode.add_argument("--staging", action="store_true", help="Use the two installed Hosts and the public Runtime")
    mode.add_argument("--controlled", action="store_true")
    parser.add_argument("--budget", type=Path)
    parser.add_argument("--go-balance-off", action="store_true")
    args = parser.parse_args()
    if args.source_dir:
        if args.staging or args.controlled or args.case != "claude-code" or not args.pi_archive or not args.pi_node_modules:
            parser.error("Pi needs isolated claude-code, --pi-archive and --pi-node-modules (offline or --live)")
        args.source_dir = args.source_dir.resolve()
        args.pi_node_modules = args.pi_node_modules.resolve()
    elif args.staging:
        if (not args.runtime_ssh or not args.lab_ssh or not args.host_ssh or not args.budget or
                not args.direct or not args.runtime_zip or not args.host_zip or not os.environ.get("XA_MASS_API_KEY")
                or os.environ.get("CI") or any(v.startswith("-") for v in (args.runtime_ssh, args.lab_ssh, args.host_ssh))):
            parser.error("Staging requires a manual run, private consumer key, verified pair, Hosts and ledger")
    elif not args.release_dir:
        parser.error("Provide --release-dir for the isolated fixture")
    if args.live and (not args.host_ssh or args.host_ssh.startswith("-") or not args.budget or os.environ.get("CI")):
        parser.error("Live requires an approved SSH target, a durable --budget directory and a manual run")
    if (args.live or args.staging) and args.case == "claude-code" and not args.go_balance_off:
        parser.error("Verify subscription coverage and --go-balance-off first")
    if (args.live or args.controlled or args.staging) and args.case == "claude-code":
        if not args.claude or not args.claude.is_file():
            parser.error("Provide --claude for the isolated client")
        args.claude = args.claude.resolve()
    os.umask(0o077)
    args.output.mkdir(parents=True, exist_ok=False)
    evidence = dict(stage="prepare", case=args.case, live=args.live or args.staging, staging=args.staging, passed=False, redis={})
    executions, project, budget = [], {}, {}
    try:
        with tempfile.TemporaryDirectory(prefix="xa-coding-") as tmp:
            if args.staging:
                import public_coding
                public_coding.run(args, Path(tmp), evidence, project, executions, budget)
            else:
                run(args, Path(tmp), evidence, project, executions, budget)
    except Exception as e:
        evidence.update(error=type(e).__name__)
        if type(e) == ValueError and e.__traceback__:
            import traceback
            last = traceback.extract_tb(e.__traceback__)[-1]
            if Path(last.filename).name == "coding_host.py" and last.name == "check":
                evidence["failure"] = str(e)
    finally:
        for name, payload in (("summary", evidence), ("executions", executions), ("coding-task", project), ("budget", budget)):
            (args.output / (name + ".json")).write_text(json.dumps(payload, indent=2) + "\n")
    print(args.case, evidence["stage"], evidence.get("error", ""), len(executions))
    return 0 if evidence["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())
