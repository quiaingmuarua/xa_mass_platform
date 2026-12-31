"""Bind one operation's external decisions, then observe declared standing Worker groups."""

import json

import batch_checks_upgrade
import xa_llm_probe
from .common import api, canonical, digest, need, observe, private, wait_for


def policies(cfg):
    return dict(
        member=getattr(cfg, "member", {}),
        models=getattr(cfg, "models", {}),
        workers=getattr(cfg, "standing", {}),
        workerInventorySha256=digest(canonical(getattr(cfg, "standing_ids", {}))),
    )


def decisions(path):
    def unique(items):
        result = dict(items)
        need(len(result) == len(items), "DUPLICATE_INPUT", "Use each decision field exactly once.")
        return result

    if not path:
        return None
    info = private(path).stat()
    need(info.st_uid == 0 and info.st_size <= 1048576, "PRIVATE_INPUT", "Use a root-owned private JSON file.")
    data = json.loads(path.read_bytes(), object_pairs_hook=unique)
    need(isinstance(data, dict), "INPUT_FIELDS", "Use the exact dry-run input template.")
    return data


def plan(cfg, previous, doc, auto, batch=None, *, grant=None):
    binding = dict(
        deploymentId=cfg.id,
        sourceOperationId=(previous or {}).get("operationId"),
        targetVersion=cfg.identity["tag"],
        targetPayload=cfg.identity.get("payload"),
    )
    if grant is not None:
        binding["memberGrantSha256"] = grant
    template = dict(binding)
    missing = []
    if auto:
        template["acceptance"] = {**xa_llm_probe.requests(cfg), "authorized": False}
        missing.append("acceptance.authorized")
    if batch:
        template["batchChecks"] = batch_checks_upgrade.price_input(batch)
        missing.append("batchChecks.pricesPoints")
    if doc is not None:
        need(
            set(doc) == set(template) and all(doc[k] == v for k, v in binding.items()),
            "INPUT_BINDING",
            "Rerun dry-run and review decisions for this installation and exact target.",
        )
        if auto:
            need(
                canonical(doc["acceptance"]) == canonical(xa_llm_probe.requests(cfg)),
                "CALL_AUTHORIZATION",
                "Authorize exactly one request per configured entrypoint for this operation.",
            )
        if batch:
            batch_checks_upgrade.validate(doc["batchChecks"], template["batchChecks"])
        missing.clear()
    return dict(
        ready=not missing,
        requiredInputs=missing,
        inputTemplate=template if missing else None,
        plannedChanges=[key for key in ("acceptance", "batchChecks") if key in template],
    )


def check_decisions(op, doc, cfg):
    active = op.get("inputs")
    need(
        op.get("policy", policies(cfg)) == policies(cfg),
        "OPERATION_POLICY",
        "Restore the original verification settings before resuming.",
    )
    need(
        (active is None and doc is None and "inputSha256" not in op)
        or (
            active is not None
            and digest(canonical(active)) == op.get("inputSha256")
            and (doc is None or canonical(active) == canonical(doc))
        ),
        "INPUT_DRIFT",
        "Resume with the original operation decisions. Do not authorize another call.",
    )


def standing(svc, groups, before=None, *, wait=False):
    result = {}
    for name, minimum in groups.items():
        prefix = "runtime-view/worker-groups/" + name + "/workers:"
        page = api(svc, prefix + "preview", 1000)
        rows = page["workers"]
        ids = sorted({r["workerId"] for r in rows})
        need(
            not page["unreadableCount"]
            and len(ids) == len(rows) == page["sampledCount"]
            and all(
                row["workerGroupId"] == name and row["endpointManagerId"] == "runtime-websocket"
                for row in rows
            ),
            "WORKER_SAMPLE",
            "Check the standing WebSocket Worker group " + name,
        )
        expected = getattr(getattr(svc, "cfg", None), "standing_ids", {}).get(name)
        ownership = sorted(
            (r["workerId"], r.get("providerUserId"), r.get("providerOwnerStatus")) for r in rows
        )
        result[name] = dict(
            observed=len(ids),
            identitySha256=digest(canonical(ownership)),
            minimum=minimum,
            coverage="sample_limit" if len(ids) == 1000 else "complete",
            registrationSource="runtime_preview",
        )
        if expected:
            need(
                sorted(digest(wid.encode()) for wid in ids) == expected,
                "WORKER_INVENTORY",
                "Check the reviewed Worker identities for " + name,
                actual=result,
            )
            result[name].update(registrationSource="reviewed_inventory", matched=len(expected))
        if before is not None:
            need(
                name in before and before[name]["identitySha256"] == result[name]["identitySha256"],
                "WORKER_DRIFT",
                "Review changed standing identities before admission.",
                actual=result,
            )

        def read(path, data):
            return api(svc, path.lstrip("/"), data)

        # Keep the exact registration sample. Recheck only identities still reconnecting.
        connected, hot = set(), set()

        def observe_pending():
            remaining = [wid for wid in ids if wid not in connected or wid not in hot]
            network = observe(read, "/endpoint-managers/runtime-websocket/workers:network-observe", remaining)
            schedule = observe(read, "/worker-groups/" + name + "/workers:scheduling-observe", remaining)
            connected.difference_update(remaining)
            hot.difference_update(remaining)
            connected.update(w for w in remaining if network[w] == "connected")
            hot.update(w for w in remaining if schedule[w] in ("held-hot", "hot-score-overdue"))
            result[name].update(
                connected=len(connected), activeHot=len(hot), connectedHot=len(hot & connected)
            )
            return len(hot & connected) >= minimum

        if not wait:
            observe_pending()
        else:
            need(
                len(ids) >= minimum and wait_for(observe_pending, 45),
                "STANDING_CAPACITY",
                "Check reconnects and scheduling for " + name,
                status="pending_acceptance",
                actual=result,
                retryable=True,
            )
    return result
