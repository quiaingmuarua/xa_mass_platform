"""One-shot upgrade decisions and bounded business continuity observations."""

from decimal import Decimal
import json
import re

from . import database
from .common import Problem, canonical, digest, need, private, secret
from .verify import observe


def api(svc, route, body=None, *, method=None, token=None, expected=(200,), headers=None, timeout=10):
    path = "/api/v1/" + route
    auth = {"Authorization": "Bearer " + (token or secret(svc.cfg.admin)), **(headers or {})}
    code, raw = svc.request(path, headers=auth, observation=body, method=method, timeout=timeout)
    if code not in expected:
        raise Problem(
            "BUSINESS_API",
            "Check " + path.split("?")[0] + " and the current operation before retrying.",
            actual={"httpStatus": code},
            status="pending_acceptance",
            retryable=True,
        )
    if code in (204, 401, 403):
        return None
    return json.loads(raw)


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


def check_price(value):
    need(
        isinstance(value, str)
        and re.fullmatch(r"(0|[1-9][0-9]{0,9})(\.[0-9]{1,6})?", value)
        and 0 < Decimal(value) <= Decimal("9007199254.740991"),
        "BATCH_PRICE",
        "Supply a positive USD string with at most six decimal places for each affected check.",
    )
    return format(Decimal(value).normalize(), "f")


def batch_snapshot(cfg):
    raw = database.sql("SELECT document FROM batch_checks.configuration WHERE singleton")
    if not raw:
        return None
    return json.loads(raw)


def shape(config):
    # V12 intentionally renames and clears the price. Nothing else is authorized to change.
    data = dict(config)
    data["checks"] = {
        key: {k: v for k, v in check.items() if k not in ("unitPrice", "unitPriceUsd")}
        for key, check in config["checks"].items()
    }
    return digest(canonical(data))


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
        template["acceptance"] = {**requests(cfg), "authorized": False}
        missing.append("acceptance.authorized")
    if batch:
        template["batchChecks"] = dict(
            configurationSha256=digest(canonical(batch)), pricesUsd={k: None for k in sorted(batch["checks"])}
        )
        missing.append("batchChecks.pricesUsd")
    if doc is not None:
        need(
            set(doc) == set(template) and all(doc[k] == v for k, v in binding.items()),
            "INPUT_BINDING",
            "Rerun dry-run and review decisions for this installation and exact target.",
        )
        if auto:
            need(
                canonical(doc["acceptance"]) == canonical(requests(cfg)),
                "CALL_AUTHORIZATION",
                "Authorize exactly one request per configured entrypoint for this operation.",
            )
        if batch:
            b = doc["batchChecks"]
            need(
                isinstance(b, dict)
                and set(b) == {"configurationSha256", "pricesUsd"}
                and b["configurationSha256"] == template["batchChecks"]["configurationSha256"]
                and isinstance(b["pricesUsd"], dict)
                and b["pricesUsd"].keys() == batch["checks"].keys(),
                "BATCH_PRICE_SCOPE",
                "Review the current configuration and every affected check.",
            )
            for value in b["pricesUsd"].values():
                check_price(value)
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


def apply_prices(svc, op, save):
    decision = (op.get("inputs") or {}).get("batchChecks")
    if not decision or op.get("priceFingerprint"):
        return
    path = "batch-checks/configuration"
    view = api(svc, path)
    saved = view["saved"]
    doc = saved["configuration"]
    prices = {k: check_price(v) for k, v in decision["pricesUsd"].items()}
    need(
        doc["checks"].keys() == prices.keys() and shape(doc) == op["batchShape"],
        "BATCH_DRIFT",
        "Batch configuration changed outside the authorized price update.",
    )
    intended = {
        **doc,
        "checks": {key: {**row, "unitPriceUsd": prices[key]} for key, row in doc["checks"].items()},
    }
    if doc != intended:
        need(
            all(row.get("unitPriceUsd") == "" for row in doc["checks"].values()),
            "BATCH_DRIFT",
            "Review existing prices before proceeding. No overwrite attempted.",
        )
        prior = op.setdefault("priceSource", saved["fingerprint"])
        need(prior == saved["fingerprint"], "BATCH_DRIFT", "Reconcile the previous save before retrying.")
        save()
        view = api(svc, path, dict(expectedFingerprint=prior, configuration=intended), method="PUT")
        saved = view["saved"]
    need(saved["configuration"] == intended, "BATCH_SAVE", "Saved prices differ from approved input.")
    if view["effective"]["fingerprint"] != saved["fingerprint"]:
        api(svc, path + ":activate", dict(expectedFingerprint=saved["fingerprint"]))
    # Verify reads the live configuration and catalog once, just before admission.
    op["priceFingerprint"] = saved["fingerprint"]
    save()


def check_catalog(view, catalog):
    saved, effective = view["saved"], view["effective"]
    actual = {c["checkId"]: c["unitPriceUsd"] for c in catalog["checks"]}
    target = {k: v["unitPriceUsd"] for k, v in saved["configuration"]["checks"].items()}
    need(
        target
        and saved["fingerprint"]
        and saved["fingerprint"] == effective["fingerprint"]
        and actual == target
        and len(actual) == len(catalog["checks"]),
        "BATCH_EFFECTIVE",
        "Reconcile saved settings, effective fingerprint and live check prices.",
        status="pending_acceptance",
        retryable=True,
    )
    return actual


def assets(rank, anchor=None, *, counts_only=False):
    """One PG snapshot. Only counts, stable digests and an indexed Usage anchor leave PG."""
    sources = {
        "users": "user_id, display_name, access_key_sha256 FROM platform.users",
        "projects": "* FROM platform.user_projects",
        "suppliers": "* FROM platform.user_worker_groups",
        "keys": "id, user_id, credential_hash, name, created_at FROM llm.personal_keys",
        "assignments": "* FROM llm.key_assignments",
        "models": "* FROM llm.actual_models",
        "aliases": "* FROM llm.model_aliases",
        "prices": "* FROM llm.model_prices",
        "makers": "* FROM llm.model_providers",
        "defaults": "* FROM llm.group_defaults",
        "builtIn": "* FROM llm.builtin_channels",
        "suppliedModels": "* FROM llm.instance_models",
        "credentials": "* FROM llm.instance_credentials",
        "channels": "* FROM llm.api_provider_models",
        "providers": "* FROM llm.api_providers",
        "instances": "* FROM llm.provider_instances",
        "approvals": "* FROM llm.remote_approvals",
        "groups": "group_identity, id, enabled, name FROM llm.user_groups",
        "grants": "* FROM llm.group_channels",
        "modelsGranted": "* FROM llm.group_channel_models",
        "members": "* FROM llm.group_members",
        "customerAgents": "* FROM llm.customer_agents",
    }
    # The V10 migration owns role and Project normalization. Its stopped
    # account plan is authoritative for the transformation.
    if rank < 10:
        sources.pop("projects")
    else:
        sources.update(
            roles="* FROM platform.roles",
            customers="* FROM llm.customers",
            offers="* FROM llm.agent_offers",
            accountScope="user_id, role_id, all_projects FROM platform.users",
        )
    if rank >= 11:
        sources.update(
            wallets="user_id, balance FROM platform.credit_accounts",
            billing="group_identity, charge_credits, user_concurrency FROM llm.user_groups",
        )
    if rank >= 12:
        sources["batchSettings"] = "document FROM batch_checks.configuration"
    if rank >= 13:
        sources.update(
            keyControls="* FROM llm.personal_keys", spend="key_id, total_debited FROM llm.key_spend"
        )
    if rank >= 14:
        sources.update(
            enabled="user_id, enabled FROM platform.users",
            loginBindings="* FROM platform.external_identities",
        )
    if rank >= 15:
        sources.update(invitations="* FROM llm.invitations", enrollments="* FROM llm.invitation_enrollments")
    parts = []
    for name, projection in sources.items():
        if counts_only:
            parts.append(f"'{name}',(SELECT count(*) FROM (SELECT {projection}) t)")
            continue
        parts.append(
            f"""'{name}',(SELECT json_build_object('count',count(*),'sha256',
            encode(sha256(convert_to(coalesce(string_agg(h,'' ORDER BY h),''),'UTF8')),'hex'))
            FROM (SELECT encode(sha256(convert_to(to_jsonb(t)::text,'UTF8')),'hex') h
                  FROM (SELECT {projection}) t) hashes)"""
        )
    if counts_only:
        return json.loads(database.sql("SELECT json_build_object(" + ",".join(parts) + ")"))
    predicate = "" if anchor is None else "WHERE seq=" + str(int(anchor))
    usage = "to_jsonb(u)" if rank >= 11 else "to_jsonb(u)-'charge_credits'-'debit_status'-'debited'"
    parts.append(
        f"""'usage',(SELECT json_build_object('seq',seq,'sha256',
        encode(sha256(convert_to(({usage})::text,'UTF8')),'hex'))
        FROM llm.usage_calls u {predicate} ORDER BY seq DESC LIMIT 1)"""
    )
    return json.loads(database.sql("SELECT json_build_object(" + ",".join(parts) + ")"))


def counts(snapshot):
    return {k: row["count"] for k, row in snapshot.items() if k != "usage"}


def compare_assets(op):
    before = op["before"]
    anchor = (before.get("usage") or {}).get("seq")
    after = assets(op["sourceRank"], anchor)
    changed = [k for k, v in before.items() if v != after.get(k) and (k != "usage" or anchor is not None)]
    need(
        not changed,
        "ASSET_DRIFT",
        "Reconcile unexpected business changes using the original recovery point.",
        actual={"changed": changed},
        status="pending_acceptance",
    )
    return {"before": counts(before), "after": counts(after), "usageAnchor": anchor, "changed": []}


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
            from .common import wait_for

            need(
                len(ids) >= minimum and wait_for(observe_pending, 45),
                "STANDING_CAPACITY",
                "Check reconnects and scheduling for " + name,
                status="pending_acceptance",
                actual=result,
                retryable=True,
            )
    return result
