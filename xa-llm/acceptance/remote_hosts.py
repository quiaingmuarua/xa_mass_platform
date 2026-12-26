"""Exercise two provider-owned manager identities with the packaged Runtime and real Worker processes."""
from argparse import ArgumentParser, Namespace
from contextlib import ExitStack
import json
from pathlib import Path
import os
import subprocess
import tempfile
import time
import uuid

from archives import local_receipt, verified_runtime, require
from candidate_host import stop_process
from simulator_proof import Simulator
from fixture_channels import approve_file
from standard_runtime import create_user, standard_runtime

API = "/api/v1/llm"
HOSTS = API + "/supply/hosts"
MODELS = {"flash": "fake-flash", "pro": "fake-pro", "reasoning": "fake-reasoning"}


def managers_ready(api, run, slots):
    # Registrations survive a restart. Only observe a pair of connected, dispatchable Managers.
    managers = api.http(run.url, HOSTS)["managers"]
    ids = [m["workerId"] for m in managers]
    expected = {"remote-a": slots, "remote-b": 4}
    if len(ids) != 2 or {m["hostKey"] for m in managers} != set(expected) or not run.network_connected(ids):
        return False
    states = run.observe("/worker-groups/llm-host-managers/workers:scheduling-observe", ids)
    if not all(states.get(i) == "hot-score-overdue" for i in ids):
        return False
    for manager in managers:
        view = api.http(run.url, HOSTS + "/observe", dict(**manager, operation="DESCRIBE", offset=0))
        if sum(p["connected"] for p in view["providers"].values()) != expected[manager["hostKey"]]:
            return False
    return True


def install(api, run, witness, gate, sim, root, jar, stack, slots, *, v429=False, administrator="root1", legacy_supplier=False):
    def post(path, expected=200, **body):
        return api.http(run.url, API + path, body, expected=expected)

    def define(kind, name, **values):
        rev = api.http(run.url, API + "/supply/definitions")["revision"]
        post("/supply/definitions/" + kind, 201, revision=rev, operation="create", id=name, **values)

    for maker in ("general", "reason"):
        define("model-providers", maker, displayName=maker.title())
    for model in MODELS:
        define("models", model, modelProvider="reason" if model == "reasoning" else "general")
    children = {}
    for i, tag in enumerate(("a", "b")):
        user = "supplier" + tag
        if v429 or legacy_supplier:
            api.http(run.url, "/api/v1/users", dict(userId=user, displayName="llm-"+user,
                                                   role="operator",projectIds=[],workerProvider=True))
            secret = api.http(run.url,f"/api/v1/users/{user}/access-key",method="POST")["accessKey"]
            witness.add_credentials({user:secret})
        else:
            secret = create_user(api, run, witness, user, supply=True)
        name = "remote-" + tag
        models = ["flash", "pro" if tag == "a" else "reasoning"]
        mapping = {m: MODELS[m] for m in models}
        define("channels", name, displayName="Lab " + tag.upper(), addressMode="host",
               authentication="bearer", modelMapping=mapping)
        path = root / name
        path.mkdir(mode=0o700)
        (path / "runtime.key").write_text(secret)
        providers = {}
        for key, count, account, subset in ([("p1", slots - 4, "pro-a", models), ("p2", 4, "pro-b", ["flash"])]
                                           if tag == "a" else [("p1", 4, "max", models)]):
            (path / (key + ".key")).write_text("sk-fake-" + account)
            providers[key] = dict(apiProvider=name, apiKeyFile=key + ".key", models=subset,
                                  usageType="subscription", maxParallel=count, enabled=True)
        channel = dict(endpoint=sim.url + "/v1/messages", authentication="bearer",
                       definitionId=name, definitionRevision=1, modelMapping=mapping, addressMode="host")
        config = dict(hostKey=name, runtimeApiBaseUrl=gate.worker_url, providerAccessKeyFile="runtime.key",
                      statusFile="status.json", management=dict(enabled=True, revision=1), requireQualifiedChannels=True,
                      apiProviders={name: channel}, providers=providers)
        (path / "worker.json").write_text(json.dumps(config, indent=2))
        command = ["java", "-XX:ActiveProcessorCount=2", "-Xmx256m", f"-Djavax.net.ssl.trustStore={root / 'origins.p12'}",
                   "-Djavax.net.ssl.trustStorePassword=changeit", "-jar", str(jar), "--config", "worker.json"]
        subprocess.run(command + ["--check", "--supply-summary"], cwd=path, check=True, capture_output=True)
        if v429:
            post("/supply/approvals", revision=i, providerUserId=user, hostKey=name,
                 apiProvider=name, definitionId=name)
        else:
            approve_file(api, run, user, command, path)
        def start(command=command, path=path):
            with (path / "host.log").open("ab") as out:
                process = subprocess.Popen(command, cwd=path, stdout=out, stderr=subprocess.STDOUT)
            stack.callback(stop_process, process)
            return process
        children[name] = (start, start())

    def policy(**values):
        groups = api.http(run.url, API + "/consumption/groups")
        body = dict(revision=groups["revision"], definitionRevision=groups["definitionRevision"], **values)
        review = post("/consumption/groups/review", **body)
        post("/consumption/groups", **body, confirmation=review["confirmation"])

    if v429:
        policy(group=dict(id="lab",name="Lab",revision=0,enabled=True,description="",recommended=False,
                          routes={"general":dict(channel="remote-a",models=["flash","pro"]),
                                  "reason":dict(channel="remote-b",models=["reasoning"])}))
        policy(userId=administrator, groupId="lab")
        token = post("/keys",200,name="Remote Lab")["token"]
    else:
        policy(group=dict(id="lab", name="Lab", revision=0, enabled=True, description="", recommended=False,
                          defaults={}, channels={"remote-a": dict(scope="selected", models=["flash", "pro"]),
                                                "remote-b": dict(scope="selected", models=["reasoning"])}))
        policy(userId=administrator, groupId="lab")
        token = post("/keys", 200, name="Remote Lab", assignments={"general": "remote-a", "reason": "remote-b"},
                     authorization=api.http(run.url, API+"/consumption")["authorization"])["token"]
    witness.add_credentials({"personal": token})
    return children, token


def exercise(args, root):
    args.candidate = local_receipt(args.runtime_zip, root / "candidate.json")
    runtime = verified_runtime(args, root / "runtime")
    work = root / "work"
    work.mkdir()
    (work / "hosts").write_text("127.0.0.1 localhost\n")
    catalog = {"enabled": True,
               "candidate-count": 16, "member-creation-enabled": True}
    slots = 100 if args.hundred else 12
    options = Namespace(gateway_fixture=Path("distribution/server").resolve(), redis_image=None,
                        high_concurrency=args.hundred,
                        remote_management=True, managed=True, provider_affinity=True)
    markers = {name: "sk-fake-" + name for name in ("pro-a", "pro-b", "max")}
    with ExitStack() as stack:
        sim = Simulator(stack, work)
        api, run, witness, gate, _ = stack.enter_context(standard_runtime(
            options, work, markers, {"redis": {}}, runtime, catalog=catalog))
        if args.hundred:
            config = api.http(run.url, API + "/configuration")
            require(config["maxActiveSessions"] == 2048 and config["candidateCount"] == catalog["candidate-count"],
                    "Capacity overlay must preserve the existing Task declaration")
        children, token = install(api, run, witness, gate, sim, work, args.host_jar.resolve(), stack, slots)
        run.wait_for(lambda: len(api.http(run.url, HOSTS)["managers"]) == 2, 45, "both managers")
        targets = {e["hostKey"]: e for e in api.http(run.url, HOSTS)["managers"]}
        def view(host):
            return api.http(run.url, HOSTS + "/observe", dict(**targets[host], operation="DESCRIBE", offset=0))
        def ready():
            return all(sum(p["connected"] for p in view(host)["providers"].values()) == expected
                       for host, expected in [("remote-a", slots), ("remote-b", 4)])
        run.wait_for(ready, 45, f"{slots + 4} connected inference Workers")
        print(f"Two Host managers, {slots + 4} inference Workers ready", flush=True)
        if args.keep:
            (root / "login").write_text(api.key)
            (root / "personal").write_text(token)
            (root / "address").write_text(run.url)
            print("Operator", run.url + "/llm/login", "Simulator", sim.url, flush=True)
            while not (root / "finish").exists():
                require(run.process.poll() is None, "Runtime stopped")
                time.sleep(1)
        else:
            verify(api, run, sim, view, targets, work, children, args.browser)


def check_conflict(api, run, work):
    """Two signed-in pages submit serially. A stale edit must not widen the model subset."""
    from operator_journey.browser import Workspace, click
    from playwright.sync_api import expect

    def edit():
        page = ui.login(api.key)
        page.goto(run.url + "/llm/providers?tab=hosts")
        page.locator(".live .headline").filter(has_text="remote-a").click()
        row = page.locator(".live .inst").filter(has=page.get_by_text("p1", exact=True))
        click(row, "调整并发")
        drawer = page.locator(".el-drawer:visible")
        expect(drawer.get_by_role("checkbox", name="pro")).to_have_count(0)
        return drawer

    def save(drawer, status):
        with drawer.page.expect_response(lambda r: r.url == run.url + HOSTS + "/instances") as response:
            click(drawer, "保存修改")
        require(response.value.status == status, "Unexpected editor status")

    with ExitStack() as stack:
        ui = Workspace(stack, api.gate)
        first, second = edit(), edit()
        first.get_by_role("spinbutton").fill("3")
        second.get_by_role("spinbutton").fill("2")
        save(second, 200)
        save(first, 409)
        click(first, "重新读取")
        expect(first.get_by_role("checkbox", name="pro")).to_have_count(0)
        expect(first.get_by_role("spinbutton")).to_have_value("2")
        first.get_by_role("spinbutton").fill("3")
        save(first, 200)
        actual = json.loads((work / "remote-a/worker.json").read_text())["providers"]["p1"]
        require(actual["models"] == ["flash","pro"] and actual["maxParallel"] == 3 and not actual["enabled"],
                "Capacity edit changed a fixed model subset or re-enabled the account")
        print("Browser conflict: 200, 409, reload, 200. Flash and Pro unchanged, capacity 3, disabled.", flush=True)


def verify(api, run, sim, view, targets, work, children, browser):
    target = targets["remote-a"]
    def change(op, version, **changes):
        return dict(**target, operation=op, operationId=str(uuid.uuid4()), bootId=version["bootId"],
                    providerId="p1", expectedRevision=version["revision"], **changes)
    def write(body, expected=200):
        return api.http(run.url, HOSTS + "/instances", body, expected=expected)
    a, b = view("remote-a"), view("remote-b")
    write(change("CONFIGURE", a, models=["flash"], maxParallel=4), 409)
    disable = change("DISABLE", a)
    for field in ("workerId", "providerUserId", "hostKey"):
        write({**disable, field: targets["remote-b"][field]}, 409)
    write(dict(disable, endpoint="https://example.invalid"), 400)
    require(view("remote-a")["revision"] == a["revision"], "Rejected request changed configuration")
    receipt = write(disable)
    require(write(disable)["revision"] == receipt["revision"], "Repeated operation changed revision")
    run.wait_for(lambda: view("remote-a")["providers"]["p1"]["state"] == "disabled", 15, "withdrawal")
    if browser:
        check_conflict(api, run, work)
    write(change("CONFIGURE", view("remote-a"), models=["flash"], maxParallel=4), 409)
    draft = change("RESIZE", view("remote-a"), maxParallel=4)
    write(dict(draft, models=["flash"]), 400)
    receipt = write(draft)
    write(disable, 409)
    write(dict(draft, maxParallel=3), 409)
    require(write(draft)["revision"] == receipt["revision"], "Repeated edit")
    write(change("ENABLE", receipt))
    run.wait_for(lambda: view("remote-a")["providers"]["p1"]["connected"] == 4, 30, "resize")
    require(view("remote-b")["revision"] == b["revision"], "Wrong target")
    require(json.loads((work / "remote-a/worker.json").read_text())["providers"]["p1"]["maxParallel"] == 4,
            "Uncommitted capacity")
    start, old = children["remote-a"]
    stop_process(old)
    run.wait_for(lambda: not run.network_connected([target["workerId"]]), 15, "manager disconnect")
    status = work / "remote-a/status.json"
    status.unlink(missing_ok=True)
    child = start()
    def reconnected():
        require(child.poll() is None, "Restarting Host exited")
        return (status.exists() and json.loads(status.read_text())["managerState"] == "socket_open"
                and run.network_connected([target["workerId"]]))
    run.wait_for(reconnected, 35, "manager reconnect")
    def state():
        return run.observe("/worker-groups/llm-host-managers/workers:scheduling-observe", [target["workerId"]])[target["workerId"]]
    # A physical reconnect preserves the current recovery deadline. It need not be claimable yet.
    print("Reconnected scheduling", state(), flush=True)
    run.wait_for(lambda: state() == "hot-score-overdue", 60, "manager eligibility after reconnect")
    run.wait_for(lambda: view("remote-a")["providers"]["p1"]["connected"] == 4, 30, "restart")
    restored = view("remote-a")
    require(restored["bootId"] != a["bootId"], "Expected fresh process")
    write(dict(change("DISABLE", restored), bootId=a["bootId"]), 409)
    require(view("remote-a")["revision"] == restored["revision"], "Old process accepted a write")
    require(not sim.control()["recent"], "Configuration submitted inference")


if __name__ == "__main__":
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("--runtime-zip", required=True, type=Path)
    parser.add_argument("--host-jar", required=True, type=Path)
    parser.add_argument("--hundred", action="store_true", help="Use the packaged capacity overlay and 100 + 1 connections on A.")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--keep", type=Path, help="Private, new lab directory. Create finish there to stop.")
    mode.add_argument("--browser", action="store_true", help="Also check conflict recovery in two Chromium contexts.")
    args = parser.parse_args()
    os.umask(0o077)
    if args.keep:
        args.keep.mkdir(mode=0o700)
        exercise(args, args.keep.resolve())
    else:
        with tempfile.TemporaryDirectory() as temp:
            exercise(args, Path(temp))
