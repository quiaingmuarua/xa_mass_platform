"""Read-only capability and acceptance checks. Never initiate inference."""

import json
import re

from verify_upgrade import request_page, verify_llm
from .common import Problem, canonical, digest, need, private, read_json, secret, wait_for


def pending(reason):
    raise Problem("BUSINESS_EVIDENCE", reason, status="pending_acceptance", retryable=True)


def observe(read, path, ids):
    result = {}
    for start in range(0, len(ids), 100):
        batch = ids[start : start + 100]
        states = read("/runtime-view" + path, batch)["statesByWorkerId"]
        if set(states) != set(batch):
            pending("Incomplete Worker observation. Check connectivity and scheduling.")
        result.update(states)
    return result


def inventory(read, expected, reviewed):
    page = read("/runtime-view/worker-groups/chat-workers/workers:preview", 1000)
    workers = page["workers"]
    if page["unreadableCount"] or page["sampledCount"] >= 1000 or len(workers) != page["sampledCount"]:
        pending("Incomplete Worker inventory. Resolve unreadable or truncated registration evidence.")
    active = {}
    external = []
    coordinates = set()
    seen = {}
    recovery = set(expected["recovery"]) if expected else set()
    for row in workers:
        wid = row["workerId"]
        sha = digest(wid.encode())
        if sha in seen:
            pending("Duplicate Worker identity.")
        seen[sha] = wid
        if sha in recovery:
            if row.get("providerOwnerStatus") != "unassociated":
                pending("An old identity acquired an unexpected supplier.")
            continue
        properties = row.get("workerProperties") or {}
        host = properties.get("llm.hostKey")
        instance = properties.get("llm.providerId")
        local = properties.get("llm.apiProvider")
        definition = properties.get("llm.qualifiedApiProvider")
        owner = row.get("providerUserId")
        if row["endpointManagerId"] == "runtime-websocket":
            if (
                row.get("providerOwnerStatus") != "registered"
                or (owner, host, local, definition) not in reviewed
            ):
                if expected:
                    pending("Check channel approval and supplier for Worker digest " + sha[:12])
                continue
            external.append(wid)
        elif not expected:
            continue
        elif (
            row.get("providerOwnerStatus") != "built-in"
            or row["endpointManagerId"] != "system-builtin"
            or owner
        ):
            pending("Verify built-in registration and endpoint.")
        if expected:
            coord = (host, instance, str(properties.get("llm.replica")))
            if coord in coordinates:
                pending("Duplicate deployment, instance and replica coordinate.")
            coordinates.add(coord)
            active[sha] = [
                *coord,
                local,
                definition,
                str(properties.get("llm.definitionRevision")),
                sorted(json.loads(properties["chat.models"])),
                owner,
            ]

    network = observe(read, "/endpoint-managers/runtime-websocket/workers:network-observe", external)
    connected = sum(v == "connected" for v in network.values())
    if not expected:
        if not connected:
            pending("Check approved, connected suppliers in the bounded Worker preview.")
        return None
    missing = expected["workers"].keys() - active.keys()
    unexpected = seen.keys() - expected["workers"].keys() - recovery
    changed = {
        sha for sha in active.keys() & expected["workers"].keys() if active[sha] != expected["workers"][sha]
    }
    absent = recovery - seen.keys()
    failures = missing | unexpected | changed | absent
    if failures or connected != len(external):
        pending(
            f"Worker inventory mismatch. Missing {len(missing)}, unexpected {len(unexpected)}, "
            f"changed {len(changed)}, missing recovery {len(absent)}, connected {connected}/{len(external)}. "
            f"Check {next(iter(sorted(failures)), '')[:12]}"
        )
    states = observe(read, "/worker-groups/chat-workers/workers:scheduling-observe", list(seen.values()))
    for sha, wid in seen.items():
        if states[wid] not in ({"recovery"} if sha in recovery else {"hot-score-overdue", "held-hot"}):
            pending("Unexpected scheduling state for Worker digest " + sha[:12])
    return dict(
        declared=len(active),
        registered=len(seen),
        connected=connected,
        installed=len(active) - connected,
        scheduling=len(active),
        recovery=len(recovery),
        missing=0,
        unexpected=0,
        unreadable=0,
        sha256=digest(canonical(expected)),
    )


def history(read, calls):
    if len(calls) != 2 or len(set(calls)) != 2:
        pending("Check both distinct accepted call IDs.")
    lines = []
    for call in calls:
        rows = read("/llm/usage/history?scope=global&callId=" + call)["rows"]
        if len(rows) != 1 or rows[0]["callId"] != call:
            pending("Previously accepted Usage evidence is unavailable.")
        lines.append(rows[0])
    return digest(canonical(lines))


def verify(svc, activation, accepted=None):
    cfg = svc.cfg
    key = secret(cfg.admin)
    headers = {"Authorization": "Bearer " + key}

    def read(route, observation=None):
        status, body = svc.request("/api/v1" + route, headers=headers, observation=observation)
        if status != 200:
            pending("Check the administrator and enabled application at " + route.split("?")[0])
        return json.loads(body)

    need(svc.request("/api/v1/me")[0] == 401, "AUTH_BOUNDARY", "Inspect the authentication boundary.")
    if read("/me").get("role", {}).get("id") != "admin":
        pending("Provide a valid administrator login.")
    for route in ("/", "/docs/", "/runtime/workers"):
        status, page, no_store = request_page(svc.request, route)
        if status != 200 or not no_store or "<html" not in page:
            pending("Check packaged HTML and Cache-Control at " + route)
    for route in ("/users", "/projects", "/worker-groups", "/pools"):
        read(route)
    if cfg.apps["batch-checks"]:
        data = read("/batch-checks/configuration")
        if not (
            read("/batch-checks/catalog").get("checks")
            and data["effective"]["fingerprint"]
            and data["saved"]["fingerprint"]
            and read("/projects/batch-checks")
        ):
            pending("Check the saved and effective Batch Checks catalog and its Project.")
    if cfg.apps["messages"]:
        if not read("/messages/catalog").get("applications") or not read("/projects/messages"):
            pending("Check the configured Messages applications and Project.")
    if not cfg.apps["llm"]:
        return {"checks": cfg.apps}
    if read("/llm/usage/storage").get("status") != "ready":
        pending("Check Usage storage health.")
    if "managed-supply" in cfg.checks:
        supply = read("/llm/supply")
        if not supply.get("available") or not any(
            p.get("enabled") and p.get("credentialConfigured") and p.get("installedWorkers", 0) > 0
            for p in supply.get("providers", {}).values()
        ):
            pending("Check managed credentials and register an instance in the workspace.")
    if "remote-management" in cfg.checks:
        hosts = read("/llm/supply/hosts")
        if not hosts.get("enabled") or hosts.get("truncated") or not hosts.get("managers"):
            pending("Connect a registered Manager Worker and verify its Host.")
    reviewed = set()
    if "remote-supply" in cfg.checks:
        approvals = read("/llm/supply/approvals")["approvals"]
        suppliers = {u["userId"] for u in read("/users") if u.get("workerProvider") and u.get("hasAccessKey")}
        reviewed = {
            (a["providerUserId"], a["hostKey"], a["apiProvider"], a["definitionId"])
            for a in approvals
            if a.get("review") and a["providerUserId"] in suppliers
        }
    fleet = inventory(read, cfg.inventory, reviewed) if "remote-supply" in cfg.checks or cfg.inventory else None
    if fleet and "managed-supply" in cfg.checks:
        if sum(p["installedWorkers"] for p in supply["providers"].values()) != fleet["installed"]:
            pending("Check all configured built-in Workers against the inventory.")
    if "remote-supply" in cfg.checks and fleet and not fleet["connected"]:
        pending("Check connected suppliers.")
    catalog = read("/llm/catalog")
    if not (
        catalog.get("enabled")
        and catalog.get("models")
        and catalog.get("consumptionEnabled")
        and catalog.get("requireQualifiedChannels")
    ):
        pending("Check the model catalog and personal consumption settings.")
    if accepted is not None:
        # A restart can empty the live observation window. Use immutable, already accepted call IDs.
        if history(read, accepted["callIds"]) != accepted["historySha256"] or fleet != accepted.get(
            "inventory"
        ):
            pending("Historical Usage or Worker identities changed since activation.")
        return accepted

    path = cfg.evidence / "calls.json"
    if not path.exists():
        pending("Supply the two authorized Message IDs and operationId in calls.json, then rerun deploy.")
    data = read_json(private(path))
    calls = [data.get("native"), data.get("playground")]
    if data.get("operationId") != activation["operationId"] or not all(
        isinstance(mid, str) and re.fullmatch("[a-zA-Z0-9_.:-]{1,128}", mid) for mid in calls
    ):
        pending("Check the acceptance operation and Message IDs.")
    if not wait_for(
        lambda: all(read("/llm/usage/history?scope=global&messageId=" + mid)["rows"] for mid in calls), 8
    ):
        pending("Historical calls not committed. Inspect Usage and retry only verification.")
    if "remote-management" in cfg.checks:
        for manager in hosts["managers"]:
            reply = read("/llm/supply/hosts/observe", dict(**manager, operation="DESCRIBE", offset=0))
            if not any(p.get("connected", 0) > 0 for p in reply.get("providers", {}).values()):
                pending("Check each registered Manager and its live provider inventory.")
    failures = []
    result = verify_llm(
        svc.public,
        key,
        svc.request,
        failures,
        llm_checks=cfg.checks,
        calls=calls,
        activated_at=activation["activatedAt"],
        persistent=True,
    )
    if not result["passed"]:
        pending("Verify the member's channel, execution receipt and historical Usage. " + failures[0])
    return dict(
        {k: result[k] for k in ("journeySha256", "callIds", "llmChecks")},
        inventory=fleet,
        historySha256=history(read, result["callIds"]),
    )
