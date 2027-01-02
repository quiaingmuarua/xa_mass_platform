"""XA LLM service readiness, Worker continuity and evidence for a real member call."""

from datetime import datetime, timezone
import json
import re

from deployment.common import Problem, api, canonical, digest, need, observe, pending, private, read_json, wait_for
from verify_upgrade import ordinary_member, verify_llm


def requests(cfg):
    m = cfg.models
    return dict(
        authorized=True,
        createMember=cfg.member.get("create-if-missing", False),
        userId=cfg.member["user-id"],
        group=cfg.member["group"],
        channel=m["channel"],
        requests=[
            dict(entrypoint=entry, model=m[entry + "-model"], maximumCalls=1)
            for entry in ("native", "playground")
        ],
    )


def host_counts(targets, seen, network):
    """Use the reviewed inventory for expected counts, never infer capacity from a sample."""
    hosts = {}
    for sha, (host, owner) in targets.items():
        if not owner:
            continue
        row = hosts.setdefault((host, owner), dict(
            host=host if re.fullmatch(r"[a-zA-Z0-9_.-]{1,128}", host) else "unrecognized",
            supplierDigest=digest(owner.encode())[:12], total=0, registered=0, connected=0))
        row["total"] += 1
        row["registered"] += sha in seen
        row["connected"] += network.get(seen.get(sha)) == "connected"
    return sorted(hosts.values(), key=lambda row: (row["host"], row["supplierDigest"]))


HOST_CHECK = (
    "Allow reconnects, then rerun deploy. On the affected Host check its statusFile and "
    "systemctl status xa-mass-llm-worker.service (or its configured unit). "
    "Check exhausted replicas separately from registration or approval errors."
)


def inventory(read, expected, reviewed, *, snapshot=None, selection=None, reconnect=False, baseline=None):
    page = read("/runtime-view/worker-groups/chat-workers/workers:preview", 1000)
    workers = page["workers"]
    if page["unreadableCount"] or page["sampledCount"] >= 1000 or len(workers) != page["sampledCount"]:
        pending("Incomplete Worker inventory. Resolve unreadable or truncated registration evidence.")
    active = {}
    external = []
    registered = {}
    selected = {}
    legacy = set()
    instances = set()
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
                    pending("Check Provider registration and channel approval for Worker digest " + sha[:12]
                            + " in XA LLM > Remote Host. Verify the supplier's chat-workers grant.")
                continue
            external.append(wid)
            registered[sha] = (host, owner)
            instances.add((host, instance))
            single = not any(k in properties for k in ("chat.messages.models", "chat.responses.models"))
            if single:
                legacy.add(wid)
            if selection and definition == selection["channel"]:
                # Both activation calls require Messages. Never accept a Responses-only
                # replica just because its model also appears in the union.
                key = "chat.models" if single else "chat.messages.models"
                selected[wid] = set(json.loads(properties.get(key, "[]")))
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

    network_path = "/endpoint-managers/runtime-websocket/workers:network-observe"
    network = observe(read, network_path, external)
    identity = digest(canonical([sorted(seen), registered]))
    if baseline and baseline["identitySha256"] != identity:
        pending(
            "Review changed chat Worker identities and approvals before admission.",
            expected=baseline["identitySha256"],
            actual=identity,
        )

    # A ready model does not prove the other Hosts have reconnected. Keep the
    # pre-maintenance offline set distinct from losses during this operation.
    prior_offline = set() if expected else set((baseline or {}).get("offlineSha256", []))
    if reconnect and (expected or baseline):
        waiting = {
            wid
            for sha, wid in seen.items()
            if sha in registered and sha not in prior_offline and network[wid] != "connected"
        }
        if waiting:

            def restored():
                network.update(observe(read, network_path, sorted(waiting)))
                waiting.difference_update({w for w in waiting if network[w] == "connected"})
                return not waiting

            if not wait_for(restored, 45):
                pending(
                    "Previously connected chat Workers have not returned. " + HOST_CHECK,
                    actual={
                        "missingConnections": len(waiting),
                        "hosts": host_counts(registered, seen, network),
                    },
                )
    if selection and (selected or not selection.get("managed")):
        required = {r["model"] for r in selection["requests"]}
        need(
            required <= set().union(*selected.values()),
            "ACCEPTANCE_WORKERS",
            "Check the approved channel and model coverage on the enrolled Workers.",
        )

        # Registration survives a restart. Wait for live scheduling of each intended model.
        def available():
            candidates = [wid for wid in selected if network[wid] == "connected"]
            states = observe(read, "/worker-groups/chat-workers/workers:scheduling-observe", candidates)
            # A reconnect can leave a future recheck coordinate. HELD_HOT alone is not due.
            models = set().union(
                *(
                    selected[w]
                    for w in candidates
                    if states[w] == "hot-score-overdue" or not reconnect and states[w] == "held-hot"
                )
            )
            if required <= models:
                return True
            if reconnect:
                network.update(
                    observe(
                        read,
                        "/endpoint-managers/runtime-websocket/workers:network-observe",
                        [w for w in selected if network[w] != "connected"],
                    )
                )
            return False

        if not (wait_for(available, 45) if reconnect else available()):
            pending("Wait for an eligible connected Worker for each approved model. " + HOST_CHECK)
    connected = sum(v == "connected" for v in network.values())
    if snapshot is not None:
        snapshot.update(
            registered=len(seen),
            approvedExternal=len(registered),
            registeredInstances=len(instances),
            legacyConnected=sum(network.get(w) == "connected" for w in legacy),
            connected=connected,
            identitySha256=identity,
            offlineSha256=sorted(digest(w.encode()) for w in external if network[w] != "connected"),
            hosts=host_counts(registered, seen, network),
            versionEvidence="not_observed",
            identitySource="reviewed_inventory" if expected else "runtime_preview",
        )
    if not expected:
        if not connected:
            if not registered:
                pending("No approved external Worker found. Check remote supply, channel approval and the "
                        "supplier's chat-workers grant. See examples/xa-llm/README.md.")
            pending(HOST_CHECK, actual={"registeredHosts": host_counts(registered, seen, network)})
        return None
    missing = expected["workers"].keys() - active.keys()
    unexpected = seen.keys() - expected["workers"].keys() - recovery
    changed = {
        sha for sha in active.keys() & expected["workers"].keys() if active[sha] != expected["workers"][sha]
    }
    absent = recovery - seen.keys()
    failures = missing | unexpected | changed | absent
    if failures or connected != len(external):
        targets = {sha: (item[0], item[7]) for sha, item in expected["workers"].items()}
        hosts = host_counts(targets, seen, network)
        total = sum(h["total"] for h in hosts)
        pending(
            f"Worker inventory mismatch. Missing {len(missing)}, unexpected {len(unexpected)}, "
            f"changed {len(changed)}, missing recovery {len(absent)}, connected {connected}/{total}. "
            + (f"Check Worker digest {min(failures)[:12]} against the reviewed inventory. " if failures else "")
            + HOST_CHECK,
            expected={"externalWorkers": total}, actual={"connected": connected, "hosts": hosts}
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


def history(read, calls, received=None):
    """Reuse committed rows verified in this invocation. On resume read any older receipt by ID."""
    if len(calls) != 2 or len(set(calls)) != 2:
        pending("Check both distinct accepted call IDs.")
    lines = []
    for call in calls:
        rows = ([received[call]] if received and call in received else
                read("/llm/usage/history?scope=global&callId=" + call)["rows"])
        if len(rows) != 1 or rows[0]["callId"] != call:
            pending("Previously accepted Usage evidence is unavailable.")
        lines.append(rows[0])
    return digest(canonical(lines))


SELECT_CALLS = (
    "Open /llm/usage on the trusted console. Check the same member and personal Key, then append "
    "--accept-calls NATIVE_ID PLAYGROUND_ID to the same deploy command. Use Message IDs, not call IDs. "
    "Never resend an uncertain request."
)


def discover_calls(read, activation, users):
    """Propose one unambiguous pair. The normal live and historical verifier still decides eligibility."""
    since = round(datetime.fromisoformat(activation["activatedAt"].replace("Z", "+00:00")).timestamp() * 1000)
    members = {u["userId"] for u in users if ordinary_member(u)}
    page = read("/llm/usage/history?scope=global&outcome=completed&limit=100")
    groups = {}
    counts = {"native": 0, "playground": 0}
    for line in page["rows"]:
        call = line["call"]
        entry = call["entrypoint"]
        if (entry not in ("native", "playground") or call["startedAt"] < since
                or call["userId"] not in members or not call.get("consumptionKeyId")
                or not call.get("messageId") or entry == "playground" and not call.get("streaming")):
            continue
        pair = groups.setdefault((call["userId"], call["consumptionKeyId"]), {"native": [], "playground": []})
        pair[entry].append(line)
        counts[entry] += 1
    pairs = [pair for pair in groups.values() if pair["native"] and pair["playground"]]
    if not pairs:
        pending("No matching member and Key pair yet. Check committed Usage before sending any missing "
                "authorized call. Do not repeat completed calls. See examples/xa-llm/README.md. "
                + SELECT_CALLS, expected={"native": 1, "playground": 1},
                actual={"activatedAt": activation["activatedAt"], "recentCandidates": counts})
    if len(pairs) != 1 or any(len(rows) != 1 for rows in pairs[0].values()):
        pending("Several calls match this activation. " + SELECT_CALLS)
    return [pairs[0][entry][0] for entry in ("native", "playground")]


def select_calls(read, activation, users, path, selection):
    if selection and len(selection) == 2:
        return selection, None
    if not selection and path.exists():
        data = read_json(private(path))
        if data.get("operationId") == activation["operationId"]:
            return [data.get("native"), data.get("playground")], None
    proposal = discover_calls(read, activation, users)
    return [line["call"]["messageId"] for line in proposal], proposal


def confirm_calls(activation, proposal, result, selection):
    ids = [line["callId"] for line in proposal]
    if ids != result["callIds"]:
        pending("Usage changed during verification. " + SELECT_CALLS)
    code = digest(canonical([activation["operationId"], activation["activatedAt"], ids]))[:16]
    if selection == [code]:
        return
    summary = []
    for line in proposal:
        call = line["call"]
        summary.append(dict(entrypoint=call["entrypoint"], model=call["model"], channel=call["actualApiProvider"],
                            startedAt=datetime.fromtimestamp(call["startedAt"] / 1000, timezone.utc).isoformat(),
                            messageDigest=digest(call["messageId"].encode())[:12]))
    raise Problem("CONFIRM_CALLS",
                  ("The previous selection changed. " if selection else "")
                  + f"Review these verified calls. If intended, rerun the same deploy command with "
                    f"--accept-calls {code}. No inference will be sent.",
                  status="pending_acceptance", retryable=True, actual={"calls": summary, "confirmation": code})


def protocol_upgrade(read, managed, observations, dimensions):
    """Only old, running deployments. Use their read APIs. No credentials or endpoint values in the plan."""
    definitions = read("/llm/supply/definitions")["apiProviders"]
    groups = read("/llm/consumption/groups")["groups"]
    approvals = read("/llm/supply/approvals")["approvals"]
    local = read("/llm/supply") if managed else {}
    counts = {}
    for item in definitions.values():
        name = item.get("protocol", "anthropic_messages")
        counts[name] = counts.get(name, 0) + 1
    references = local.get("apiProviders", {})
    instances = local.get("providers", {})
    adopted = sorted({(c["definitionId"], c["definitionRevision"]) for c in references.values() if c.get("definitionId")})
    versions = sorted({(a["definitionId"], a["review"]["definitionRevision"],
                        a["review"]["fingerprint"].split(":")[0]) for a in approvals if a.get("review")})
    return dict(
        channels=len(definitions), protocols=counts, dimensions=[d["name"] for d in dimensions],
        adoptedVersions=versions, remoteReferences=len(approvals),
        managedReferences=len(references), managedInstances=len(instances), managedVersions=adopted,
        externalInstances=observations.get("registeredInstances", 0), legacyConnected=observations.get("legacyConnected", 0),
        expectedWorkerCount=observations.get("registered", sum(p["installedWorkers"] for p in instances.values())),
        expectedGrantChanges=0,
        groupChannels=sum(len(g["channels"]) for g in groups),
    )


def chat_workers(read, cfg, snapshot, *, reconnect=False, baseline=None):
    reviewed = set()
    if "remote-supply" in cfg.checks:
        approvals = read("/llm/supply/approvals")["approvals"]
        reviewed = {
            (a["providerUserId"], a["hostKey"], a["apiProvider"], a["definitionId"])
            for a in approvals
            if a.get("review") and a["providerUserId"]
        }
    selection = None
    if getattr(cfg, "member", None) and "remote-supply" in cfg.checks:
        selection = dict(requests(cfg), managed="managed-supply" in cfg.checks)
    return inventory(
        read,
        cfg.inventory,
        reviewed,
        snapshot=snapshot,
        selection=selection,
        reconnect=reconnect,
        baseline=baseline,
    )


def health(get, receipt):
    need(get("/llm/usage/storage")["status"] == "ready", "USAGE_UNAVAILABLE",
         "Check XA LLM storage. Retain the previous acceptance.", retryable=True)
    need(len(set(receipt["callIds"])) == 2 and receipt["historySha256"], "INVALID_ACCEPTANCE",
         "Reconcile the installation record without repeating model calls.")


def previous_call(svc, previous):
    """Bind one existing receipt via the indexed public API. No billing schema or history scan."""
    ids = (previous.get("acceptance") or {}).get("callIds") or []
    if not ids:
        return None
    call_id = ids[0]
    need(re.fullmatch("[0-9a-f-]{36}", call_id), "INVALID_ACCEPTANCE", "Check the installed call identity.")
    rows = api(svc, "llm/usage/history?scope=global&callId=" + call_id)["rows"]
    if not rows:
        return None  # Absence before maintenance is not a new loss.
    need(len(rows) == 1 and rows[0]["callId"] == call_id, "INVALID_ACCEPTANCE",
         "Reconcile the original call identity before maintenance.")
    return dict(callId=call_id, identity=call_identity(rows[0]))


def call_identity(line):
    row = line["call"]
    return digest(canonical([line["callId"],row["messageId"],row["userId"],row["consumptionKeyId"]]))


def verify(svc, key, read, activation, accepted, accept_calls, journey):
    cfg = svc.cfg
    anchor = activation.get("priorCall")
    if anchor and not activation.get("continuity",{}).get("verifiedUsageId"):
        rows = read("/llm/usage/history?scope=global&callId=" + anchor["callId"])["rows"]
        if len(rows) != 1 or call_identity(rows[0]) != anchor["identity"]:
            pending("The original member call is missing or changed. Reconcile the database before admission.")
        activation["continuity"]["verifiedUsageId"] = anchor["callId"]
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
    fleet = None
    if "remote-supply" in cfg.checks or cfg.inventory:
        snapshot = {}
        fleet = chat_workers(
            read, cfg, snapshot, reconnect=journey is not None, baseline=activation.get("chatBefore")
        )
        activation["chatAfter"] = snapshot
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

    if "remote-management" in cfg.checks and not activation.get("verifiedManagers"):
        # A management receipt is separate from model execution and remote JAR identity.
        if journey:
            remaining = {m["workerId"] for m in hosts["managers"]}
            def managers_ready():
                ids = list(remaining)
                network = observe(read,"/endpoint-managers/runtime-websocket/workers:network-observe",ids)
                schedule = observe(read,"/worker-groups/llm-host-managers/workers:scheduling-observe",ids)
                remaining.difference_update(w for w in ids if network[w]=="connected"
                                            and schedule[w]=="hot-score-overdue")
                return not remaining
            if not wait_for(managers_ready,45):
                pending("Allow Manager Workers to reconnect before checking Host capabilities.")
        for manager in hosts["managers"]:
            reply = read("/llm/supply/hosts/observe", dict(**manager, operation="DESCRIBE", offset=0))
            if not any(p.get("connected", 0) > 0 for p in reply.get("providers", {}).values()):
                pending("Check each registered Manager and its live provider inventory.")
        activation["verifiedManagers"] = len(hosts["managers"])
    if journey is not None:
        if accept_calls:
            return journey.confirm_existing(read, fleet, accept_calls)
        return journey.run(read, fleet)

    calls, proposal = select_calls(read, activation, read("/users"), cfg.evidence / "calls.json", accept_calls)
    if not all(
        isinstance(mid, str) and re.fullmatch("[a-zA-Z0-9_.:-]{1,128}", mid) for mid in calls
    ) or calls[0] == calls[1]:
        pending("Expected two different Message IDs. " + SELECT_CALLS)
    if not wait_for(
        lambda: all(read("/llm/usage/history?scope=global&messageId=" + mid)["rows"] for mid in calls), 8
    ):
        pending("Historical calls not committed. Inspect Usage and retry only verification.")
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
        pending("Verify the member's channel, execution receipt and historical Usage. " + failures[0] + ". " + SELECT_CALLS)
    if proposal:
        confirm_calls(activation, proposal, result, accept_calls)
    return dict(
        {k: result[k] for k in ("journeySha256", "callIds", "llmChecks")},
        inventory=fleet,
        historySha256=history(read, result["callIds"]),
    )
