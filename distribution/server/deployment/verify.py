"""Read-only capability and acceptance checks. Never initiate inference."""

import json
import re

from verify_upgrade import verify_llm
from .common import Problem, need, private, read_json, secret, wait_for


def pending(reason):
    raise Problem("BUSINESS_EVIDENCE", reason, status="pending_acceptance", retryable=True)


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
        status, page = svc.request(route)
        if status != 200 or "<html" not in page:
            pending("Check packaged pages at " + route)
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
    if "remote-supply" in cfg.checks:
        approvals = read("/llm/supply/approvals")["approvals"]
        suppliers = {u["userId"] for u in read("/users") if u.get("workerProvider") and u.get("hasAccessKey")}
        reviewed = {
            (a["providerUserId"], a["hostKey"], a["apiProvider"], a["definitionId"])
            for a in approvals
            if a.get("review") and a["providerUserId"] in suppliers
        }
        sample = read("/runtime-view/worker-groups/chat-workers/workers:preview", 100)
        ids = []
        for w in sample["workers"]:
            p = w.get("workerProperties") or {}
            binding = (
                w.get("providerUserId"),
                p.get("llm.hostKey"),
                p.get("llm.apiProvider"),
                p.get("llm.qualifiedApiProvider"),
            )
            if w.get("providerOwnerStatus") == "registered" and binding in reviewed:
                ids.append(w["workerId"])
        if not ids or not any(
            v == "connected"
            for v in read("/runtime-view/endpoint-managers/runtime-websocket/workers:network-observe", ids)[
                "statesByWorkerId"
            ].values()
        ):
            pending("Confirm a connected, approved supplier in the current 100-Worker observation.")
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
        for call in accepted["callIds"]:
            rows = read("/llm/usage/history?scope=global&callId=" + call)["rows"]
            if len(rows) != 1 or rows[0]["callId"] != call:
                pending("Previously accepted Usage evidence is unavailable.")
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
        # Target one registered Host. No lifecycle or credential operations are allowed here.
        manager = hosts["managers"][0]
        reply = read("/llm/supply/hosts/observe", dict(**manager, operation="DESCRIBE", offset=0))
        if not any(p.get("connected", 0) > 0 for p in reply.get("providers", {}).values()):
            pending("Check the registered Manager and its live provider inventory.")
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
    return {k: result[k] for k in ("journeySha256", "callIds", "llmChecks")}
