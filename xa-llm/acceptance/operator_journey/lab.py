"""Interactive Frontend Lab seeding and local manifest helpers (non-proof)."""

from collections import Counter
import json
import os
from pathlib import Path
import subprocess

from archives import require
from .client import BASE, DEFS, GROUPS, SUPPLY, ManagementClient, SupplyChanges

ORIGIN = "simulator.example.com"
ENDPOINT = "https://" + ORIGIN + "/v1/messages"
FLASH, PRO, REASON = "lab-flash", "lab-pro", "lab-reasoning"
HOST = "operator-host"

STAGES = ("empty", "supply", "authorization", "playground", "operator")
STAGE_INDEX = {name: idx for idx, name in enumerate(STAGES)}


def _wait_ready(admin, run, expected):
    def ok():
        providers = admin.request(SUPPLY)["providers"]
        if set(providers) != set(expected) or any(
            p["installedWorkers"] != expected[k]
            or p["enabled"] != bool(expected[k])
            or p["activeExecutions"]
            for k, p in providers.items()
        ):
            return False
        workers = run.workers("chat-workers", limit=100)
        if not workers:
            return False
        pairs = {w["workerId"]: w["workerProperties"]["llm.providerId"] for w in workers}
        states = run.observe("/worker-groups/chat-workers/workers:scheduling-observe", list(pairs))
        active = {w: c for w, c in pairs.items() if states.get(w) == "hot-score-overdue"}
        return Counter(active.values()) == Counter(expected)

    run.wait_for(ok, 90, "Lab workers ready")


def _selection(login):
    access = login.request(BASE + "/consumption")
    routes = {}
    for channel, scope in access["channels"].items():
        for maker in set(scope["models"].values()):
            if maker not in routes:
                routes[maker] = channel
    return dict(authorization=access["authorization"], assignments=routes)


def seed_stage(stage, api, run, witness, gate, sim, markers):
    """Advance an isolated installation to the requested stage using HTTP APIs only."""
    if stage not in STAGE_INDEX:
        raise ValueError(f"Unknown lab stage: {stage}. Expected one of {', '.join(STAGES)}")

    level = STAGE_INDEX[stage]
    admin = ManagementClient(gate, api.key)
    changes = SupplyChanges(admin.request)
    credentials = {"admin": api.key}
    summary = {"stage": stage, "channels": [], "instances": [], "groups": [], "users": ["root1"]}

    if level == 0:
        return dict(credentials=credentials, summary=summary)

    # Stage 1: supply — maker, two models, global channel, built-in instance pro-b (4 workers)
    changes.define("model-providers", "fiction", displayName="Fiction AI")
    changes.define("models", FLASH, modelProvider="fiction", displayName="Lab Flash")
    changes.define("models", PRO, modelProvider="fiction", displayName="Lab Pro")
    directory = changes.define(
        "channels",
        "subscription",
        displayName="Subscription",
        addressMode="fixed",
        authentication="bearer",
        endpoint=ENDPOINT,
        modelMapping={FLASH: "fake-flash", PRO: "fake-pro"},
    )
    changes.edit(
        "/channels/reference",
        id="subscription",
        definitionId="subscription",
        definitionRevision=directory["apiProviders"]["subscription"]["definitionRevision"],
    )
    changes.edit(
        "/instances",
        id="pro-b",
        apiProvider="subscription",
        models=[FLASH, PRO],
        maxParallel=4,
        apiKey=markers["pro-b"],
    )
    changes.edit("/instances/pro-b/enable")
    _wait_ready(admin, run, {"pro-b": 4})
    summary["channels"].append("subscription")
    summary["instances"].append("pro-b")

    if level < STAGE_INDEX["authorization"]:
        return dict(credentials=credentials, summary=summary)

    # Stage 2: authorization — Developer group, manager, alice, personal key
    draft, review = changes.review(
        group=dict(
            id="developer",
            name="Developer",
            revision=0,
            recommended=True,
            description="Interactive lab default developer group",
            enabled=True,
            channels={"subscription": dict(scope="selected", models=[FLASH, PRO])},
            defaults={},
        )
    )
    changes.apply(draft, review)
    summary["groups"].append("developer")

    admin.request(
        "/api/v1/roles",
        dict(
            id="member-issuer",
            label="LLM Admin",
            permissions=["chat.use", "chat.members.create"],
            home="/llm/",
        ),
        expected=201,
    )
    admin.request(
        "/api/v1/users",
        dict(
            userId="manager",
            displayName="Manager",
            role="member-issuer",
            projectIds=["chat"],
            workerProvider=False,
        ),
    )
    manager_key = admin.request("/api/v1/users/manager/access-key", method="POST")["accessKey"]
    witness.add_credentials({"manager": manager_key})
    credentials["manager"] = manager_key
    manager = ManagementClient(gate, manager_key)
    summary["users"].append("manager")

    alice_key = manager.member("alice")
    witness.add_credentials({"alice": alice_key})
    credentials["alice"] = alice_key
    alice = ManagementClient(gate, alice_key)
    summary["users"].append("alice")

    assign_draft, assign_review = changes.review(userId="alice", groupId="developer")
    changes.apply(assign_draft, assign_review)

    issued = alice.request(BASE + "/keys", dict(name="Lab Primary Key", **_selection(alice)))
    token = issued["token"]
    witness.add_credentials({"alice-personal": token})
    credentials["alice-personal"] = token
    summary["aliceKeyId"] = issued["key"]["keyId"]

    if level < STAGE_INDEX["playground"]:
        return dict(credentials=credentials, summary=summary)

    # Stage 3: playground — one real native Messages call for live Usage & Trace evidence
    status, body, headers = gate.request(
        "localhost",
        "POST",
        BASE + "/v1/messages",
        headers={
            "Content-Type": "application/json",
            "x-api-key": token,
            "anthropic-version": "2023-06-01",
        },
        body=json.dumps(
            dict(
                model=FLASH,
                max_tokens=64,
                messages=[dict(role="user", content=markers["prompt"])],
            )
        ),
    )
    require(status == 200, f"Lab playground seed call failed with HTTP {status}")
    mid = headers.get("x-xa-message-id") if isinstance(headers, dict) else None
    if mid:
        run.wait_for(lambda: alice.usage(mid), 15, "Lab playground usage record")
        summary["sampleMessageId"] = mid

    if level < STAGE_INDEX["operator"]:
        return dict(credentials=credentials, summary=summary)

    # Stage 4: operator — second maker/channel, quota-managed pro-a instance, unassigned guest
    changes.define("model-providers", "reason", displayName="Reason Labs")
    changes.define("models", REASON, modelProvider="reason", displayName="Lab Reasoning")
    directory = changes.define(
        "channels",
        "pro-route",
        displayName="Pro Route",
        addressMode="fixed",
        authentication="bearer",
        endpoint=ENDPOINT,
        modelMapping={FLASH: "fake-flash", REASON: "fake-reasoning"},
    )
    changes.edit(
        "/channels/reference",
        id="pro-route",
        definitionId="pro-route",
        definitionRevision=directory["apiProviders"]["pro-route"]["definitionRevision"],
    )
    changes.edit(
        "/instances",
        id="pro-a",
        apiProvider="pro-route",
        models=[FLASH, REASON],
        maxParallel=4,
        apiKey=markers["pro-a"],
    )
    changes.edit("/instances/pro-a/enable")
    _wait_ready(admin, run, {"pro-b": 4, "pro-a": 4})
    summary["channels"].append("pro-route")
    summary["instances"].append("pro-a")

    guest_key = manager.member("guest")
    witness.add_credentials({"guest": guest_key})
    credentials["guest"] = guest_key
    summary["users"].append("guest")
    return dict(credentials=credentials, summary=summary)


def detect_workspace_git_status(workspace_root, runtime_commit):
    """Return workspace HEAD commit and whether openapi.json changed since runtime_commit."""
    try:
        head = subprocess.run(
            ["git", "rev-parse", "HEAD"],
            cwd=workspace_root,
            capture_output=True,
            text=True,
            check=True,
            timeout=5,
        ).stdout.strip()
    except Exception:
        return None, False

    if not runtime_commit or head == runtime_commit:
        return head, False

    try:
        diff = subprocess.run(
            ["git", "diff", "--name-only", f"{runtime_commit}..HEAD", "--", "frontend/public/reference/openapi.json"],
            cwd=workspace_root,
            capture_output=True,
            text=True,
            timeout=5,
        )
        openapi_changed = diff.returncode == 0 and bool(diff.stdout.strip())
    except Exception:
        openapi_changed = False
    return head, openapi_changed


def _write_private(path, text):
    path.write_text(text, encoding="utf-8")
    try:
        path.chmod(0o600)
    except OSError:
        pass


def write_lab_state(
    state_dir,
    *,
    stage,
    run,
    gate,
    sim,
    proof,
    seeded,
    frontend_dist=None,
    workspace_root=None,
):
    """Write 0600 credential files and a secret-free manifest.json for interactive consumption."""
    state_dir = Path(state_dir)
    state_dir.mkdir(parents=True, exist_ok=True)
    try:
        state_dir.chmod(0o700)
    except OSError:
        pass

    credential_files = {}
    for name, secret in sorted(seeded["credentials"].items()):
        target = state_dir / f"{name}.key"
        _write_private(target, secret + "\n")
        credential_files[name] = str(target)

    runtime_info = proof.get("runtime") or {}
    runtime_commit = runtime_info.get("gitCommit")
    workspace_commit, openapi_changed = detect_workspace_git_status(
        Path(workspace_root) if workspace_root else Path.cwd(),
        runtime_commit,
    )
    stale_warning = bool(
        runtime_commit and workspace_commit and (runtime_commit != workspace_commit or openapi_changed)
    )

    manifest = {
        "interactive": True,
        "proof": False,
        "pid": os.getpid(),
        "stage": stage,
        "hostKey": HOST,
        "runtimeUrl": run.url,
        "loginUrl": run.url + "/llm/login",
        "simulatorUrl": sim.url,
        "caFile": str(gate.ca_file),
        "frontendDist": str(Path(frontend_dist).resolve()) if frontend_dist else None,
        "finishFile": str(state_dir / "finish"),
        "runtimeVersion": runtime_info.get("version"),
        "runtimeCommit": runtime_commit,
        "workspaceCommit": workspace_commit,
        "openapiChangedSinceRuntime": openapi_changed,
        "staleRuntimeWarning": stale_warning,
        "credentials": credential_files,
        "seeded": seeded["summary"],
    }
    manifest_path = state_dir / "manifest.json"
    _write_private(manifest_path, json.dumps(manifest, indent=2, ensure_ascii=False) + "\n")
    return manifest_path
