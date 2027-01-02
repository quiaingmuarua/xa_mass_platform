#!/usr/bin/env python3
"""Read-only post-upgrade verification smoke tool for XA Mass Release Preview.

Checks loopback health/metrics, PostgreSQL identity, public HTTPS page/auth boundaries,
WorkerPool observation endpoint, Nginx config warnings, and standing WorkerGroup readiness,
emitting one structured JSON evidence report without ever printing access keys.
"""
from __future__ import annotations

import argparse
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import re
import xa_mass_db
import subprocess
import sys
import urllib.error
import urllib.request


def utc_now() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def http_request(
    url: str,
    *,
    method: str = "GET",
    headers: dict[str, str] | None = None,
    body: bytes | None = None,
    timeout: int = 10,
    response_headers: dict | None = None,
) -> tuple[int, str]:
    req = urllib.request.Request(url, data=body, headers=headers or {}, method=method)
    try:
        with urllib.request.build_opener(NoRedirect).open(req, timeout=timeout) as resp:
            if response_headers is not None:
                response_headers["cache-control"] = resp.headers.get("Cache-Control", "")
            return resp.status, resp.read().decode("utf-8", errors="replace")
    except urllib.error.HTTPError as err:
        return err.code, err.read().decode("utf-8", errors="replace")


def request_page(requester, url):
    # An older reproducible ZIP can have the same mtime as the current one.
    metadata = {}
    status, html = requester(url, headers={"If-Modified-Since": "Fri, 01 Feb 1980 00:00:00 GMT"},
                             response_headers=metadata)
    return status, html, "no-store" in metadata.get("cache-control", "").lower()


def read_key_file(path: Path) -> str:
    value = path.read_text(encoding="utf-8").strip()
    if not value:
        raise ValueError(f"Access key file is empty: {path}")
    return value


def parse_expected_groups(items: list[str]) -> dict[str, int]:
    parsed: dict[str, int] = {}
    for item in items:
        if "=" not in item:
            raise ValueError(f"Expected group format GROUP=MIN_ACTIVE_HOT, got: {item}")
        group, count_str = item.split("=", 1)
        group = group.strip()
        count = int(count_str.strip())
        if not group or count < 0:
            raise ValueError(f"Invalid expected group constraint: {item}")
        parsed[group] = count
    return parsed


def _one(rows, **expected):
    if not isinstance(rows, list):
        raise ValueError
    matches = [row for row in rows if all(row[k] == v for k, v in expected.items())]
    if len(matches) != 1:
        raise ValueError
    return matches[0]


def verify_history(row, line):
    """Full parity of both views and metering evidence for controlled acceptance."""
    actual = line["call"]
    for field in ("messageId","entrypoint","outcome","userId","consumptionKeyId","model","workerId",
                  "provider","requestedApiProvider","actualApiProvider","appliedDefinitionRevision",
                  "startedAt","finishedAt","tokens","receiptVerified","terminalWritten","writeFailed"):
        if row[field] != actual[field]:
            raise ValueError("Live and persisted evidence differ")
    usage = actual["tokens"]
    if (any(type(usage.get(k)) is not int or usage[k] < 0 for k in ("input","output"))
            or line["pricing"] not in ("priced","estimated","unpriced","incomplete")
            or (line["pricing"] in ("priced","estimated")) != (line.get("valuePoints") is not None)):
        raise ValueError("Incomplete historical evidence")


def verify_execution(row, *, entry, maker, channel, upstream, since):
    """Check execution coordinates reported by an administrator view."""
    if (not channel or row["entrypoint"] != entry or row["modelProvider"] != maker
            or row["actualApiProvider"] != channel
            or type(row["appliedDefinitionRevision"]) is not int or row["appliedDefinitionRevision"] < 1
            or row["upstreamRequestModel"] != upstream or not row["upstreamModel"]
            or not since <= row["startedAt"] <= row["finishedAt"]
            or not row["workerId"] or not row["provider"]
            or entry == "playground" and row["streaming"] is not True
            or row["streaming"] is True and row["nativeStop"] is not True):
        raise ValueError("Incomplete or mismatched execution")


def ordinary_member(user):
    """Discovery and final admission must agree on the saved account, including operational exceptions."""
    if not user["enabled"] or user["role"] != "member" or "chat" not in user["projectIds"]:
        return False
    permissions = set(user["effectivePermissions"])
    return ("chat.use" in permissions and not user.get("allProjects") and not user.get("workerProvider")
            and permissions <= {"chat.use", "messages.use", "batch-checks.tasks", "platform.use",
                                "console.view", "credits.view"})


def _journey(calls, reads, fetch, activated_at, *, persistent=False):
    """Check two user-provided Message IDs using only administrator reads. Never copy the rows."""
    definitions = reads["/llm/supply/definitions"]
    if not calls or len(calls) != 2 or len(set(calls)) != 2:
        raise ValueError("Expected distinct Native and Playground Message IDs")
    since = round(datetime.fromisoformat(activated_at.replace("Z","+00:00")).timestamp() * 1000)
    policy = reads["/llm/consumption/groups"]
    owner = None
    selected = {}
    identities = []
    for entry, mid in zip(("native", "playground"), calls):
        if not re.fullmatch(r"[a-zA-Z0-9_.:-]{1,128}", mid):
            raise ValueError("Invalid Message ID")
        page = fetch("/llm/usage?scope=global&messageId=" + mid, "Usage " + entry)
        if page["scope"] != "global" or page["enabled"] is not True:
            raise ValueError("Missing Usage")
        row = _one(page["recent"], messageId=mid, entrypoint=entry, outcome="completed",
                   gatewayStatus=200, upstreamStatus=200)
        if persistent:
            from uuid import UUID
            stored = fetch("/llm/usage/history?scope=global&messageId=" + mid, "Persistent Usage " + entry)
            records = stored["rows"]
            if len(records) != 1 or stored.get("nextCursor"):
                raise ValueError("Expected exactly one historical call")
            line = records[0]
            verify_history(row, line)
            identities.append(str(UUID(line["callId"])))
        user, key = row["userId"], row["consumptionKeyId"]
        if not user or not key or owner and owner != (user, key):
            raise ValueError("Different personal credentials")
        owner = (user, key)
        member = _one(reads["/users"], userId=user)
        if not ordinary_member(member) or user == reads["/me"]["userId"]:
            raise ValueError("Expected an ordinary member")
        group = _one(policy["members"], id=user)["groupId"]
        grants = _one(policy["groups"], id=group, enabled=True)["channels"]
        model = row["model"]
        maker = definitions["actualModels"][model]["modelProvider"]
        # The requested provider records the authenticated key selection at admission.
        channel = row["requestedApiProvider"]
        grant = grants[channel]
        if (selected.setdefault(maker, channel) != channel or grant["scope"] not in ("all", "selected")
                or grant["scope"] == "selected" and model not in grant["models"]):
            raise ValueError("Key selection differs from authorized channel")
        upstream = definitions["apiProviders"][channel]["protocols"]["anthropic_messages"]["modelMapping"][model]
        if (row["writeFailed"] is not False or
                any(row[k] is not True for k in ("submitted", "receiptVerified", "terminalWritten"))):
            raise ValueError("Incomplete delivery")
        verify_execution(row, entry=entry, maker=maker, channel=channel, upstream=upstream, since=since)
        if row["finishedAt"] > page["snapshotAt"]:
            raise ValueError("Delivery is outside the observed snapshot")
    return {"verifiedCalls": ["native", "playground"],
            **({"callIds":identities} if persistent else {}),
            "journeySha256": hashlib.sha256(json.dumps(calls).encode()).hexdigest()}


def verify_llm(base, admin_key, requester, failures, *, llm_checks, calls=None, activated_at=None, persistent=False):
    """Read application boundaries without submitting an Item or returning user data."""
    initial = len(failures)
    if (not isinstance(llm_checks, list) or not all(isinstance(c, str) for c in llm_checks)
            or set(llm_checks) - {"managed-supply", "remote-supply", "remote-management"}
            or not set(llm_checks).intersection({"managed-supply", "remote-supply"})):
        failures.append("Missing or invalid activation checks for XA LLM supply")
        return {"passed": False}
    scripts = {}
    pages = ("/", "/llm/", "/llm/login", "/llm/invite", "/llm/playground", "/llm/usage", "/llm/guide", "/llm/keys", "/llm/members",
             "/llm/agents", "/llm/customers", "/llm/providers?tab=model-groups", "/llm/providers?tab=consumer-grants",
             "/llm/providers?tab=api-providers",
             "/llm/providers?tab=overview", "/llm/providers?tab=instances",
             "/llm/scheduling", "/llm/scheduling?tab=traces", "/llm/configuration")
    if "remote-supply" in llm_checks:
        pages += ("/llm/providers?tab=remote-approvals",)
    if "remote-management" in llm_checks:
        pages += ("/llm/providers?tab=hosts",)
    for route in pages:
        code, html, no_store = request_page(requester, base + route)
        if code != 200 or not no_store:
            failures.append(f"Expected fresh HTML with no-store at {route}, got HTTP {code}")
            continue
        title = "XA Mass · Worker Runtime" if route == "/" else "XA LLM"
        entry = re.search(r'<script\b[^>]*\bsrc="(/static/js/[\w.-]+\.js)"', html)
        if f"<title>{title}</title>" not in html or not entry:
            failures.append(f"Wrong HTML or missing entry at {route}")
            continue
        scripts[route] = entry[1]
    if len(scripts) == len(pages):
        if len(set(scripts.values())) != 2 or any(scripts[p] != scripts["/llm/"] for p in pages[1:]):
            failures.append("Expected independent Console and LLM scripts")
        for script in set(scripts.values()):
            code, body = requester(base + script)
            if code != 200 or not body or body.lstrip().startswith("<"):
                failures.append("Missing application script")
    if requester(base + "/llm/undeclared")[0] != 404:
        failures.append("Undeclared LLM page was reachable")
    limits = {}

    def configuration(obj):
        request, total = obj.get("maxRequestBytes"), obj.get("maxInflightInputBytes")
        if (type(request) is not int or type(total) is not int or not 1 <= request <= 32 * 1024**2
                or not request <= total <= 256 * 1024**2 or "builtInSupply" not in obj):
            return False
        supply = obj["builtInSupply"]
        if supply is not None and (not isinstance(supply, dict) or supply.get("deployment") != "built-in"):
            return False
        limits.update(maxRequestBytes=request, maxInflightInputBytes=total, builtInSupplyPresent=supply is not None)
        return True

    def fetch(route, label, *, private=True):
        url = base + "/api/v1" + route
        if requester(url)[0] != 401:
            failures.append(f"Unexpected unauthenticated response at {label}")
        metadata = {}
        status, body = requester(url, headers={"Authorization": f"Bearer {admin_key}"}, response_headers=metadata)
        if private and "no-store" not in metadata.get("cache-control", "").lower():
            failures.append(f"Expected no-store at {label}")
        if status != 200:
            raise ValueError
        return json.loads(body)

    checks = {
        "/me": lambda obj: bool(obj["userId"]) and "platform.manage" in obj["role"]["permissions"],
        "/roles": lambda obj: isinstance(obj, list) and any(r["id"] == "member" for r in obj)
            and all(r["id"] != "operator" for r in obj),
        "/users": lambda obj: isinstance(obj, list) and bool(obj),
        "/llm/catalog": lambda obj: obj["enabled"] is True and obj["consumptionEnabled"] is True
            and obj["requireQualifiedChannels"] is True and isinstance(obj["models"], list) and bool(obj["models"]),
        "/llm/usage": lambda obj: obj["scope"] == "me" and obj["enabled"] is True,
        "/llm/configuration?include=supply": configuration,
        "/llm/supply/definitions": lambda obj: obj["schemaVersion"] == 3 and bool(obj["actualModels"]) and bool(obj["apiProviders"]),
        "/llm/consumption/groups": lambda obj: bool(obj["groups"]) and bool(obj["members"]),
        "/llm/consumption": lambda obj: isinstance(obj["channels"], dict) and isinstance(obj["defaults"], dict),
        "/llm/keys": lambda obj: isinstance(obj, list),
    }
    reads = {}
    evidence = {}
    # Management has its own Workers. Neither their identities nor their count
    # can be derived from the channel approvals for inference Workers.
    if "managed-supply" in llm_checks:
        checks["/llm/supply"] = lambda obj: (obj["available"] is True
            and obj["requireQualifiedChannels"] is True and isinstance(obj["providers"], dict))
    if "remote-supply" in llm_checks:
        def reviewed(obj):
            channels = reads["/llm/supply/definitions"]["apiProviders"]
            providers = {u["userId"] for u in reads["/users"]}
            return any(a["providerUserId"] in providers and a["hostKey"] and a["apiProvider"]
                       and a["definitionId"] in channels and a.get("review")
                       and a["review"]["definitionId"] == a["definitionId"]
                       and re.fullmatch(r"v1:[a-f0-9]{64}", a["review"]["fingerprint"])
                       for a in obj["approvals"])
        checks["/llm/supply/approvals"] = reviewed
    if "remote-management" in llm_checks:
        def registered(obj):
            return (obj["enabled"] is True and obj["truncated"] is False and bool(obj["managers"])
                    and all(m["workerId"] and m["providerUserId"] and m["hostKey"] for m in obj["managers"]))
        checks["/llm/supply/hosts"] = registered
    for route, valid in checks.items():
        try:
            obj = fetch(route, route, private=route != "/llm/catalog")
            if not valid(obj):
                raise ValueError
            reads[route] = obj
        except (ValueError, KeyError, TypeError, AttributeError):
            failures.append(f"Invalid authenticated response at {route}")
    discovery = base + "/api/v1/llm/v1/models"
    denied = (requester(discovery)[0] == 401 and
              requester(discovery, headers={"Authorization": f"Bearer {admin_key}"})[0] == 403)
    if not denied:
        failures.append("Expected model discovery to reject platform login")
    if len(reads) == len(checks):
        if "remote-management" in llm_checks:
            evidence["registeredManagers"] = len(reads["/llm/supply/hosts"]["managers"])
        if "remote-supply" in llm_checks:
            evidence["reviewedSupply"] = True
        try:
            evidence.update(_journey(calls, reads, fetch, activated_at, persistent=persistent))
        except (KeyError, ValueError, TypeError, AttributeError, OverflowError):
            failures.append("Missing or inconsistent membership or activated Usage evidence")
    return {"passed": len(failures) == initial, "pages": list(pages), "reads": list(checks),
            "llmChecks": llm_checks, "platformDiscoveryDenied": denied, **limits, **evidence}


def verify_upgrade(
    *,
    public_base_url: str,
    loopback_base_url: str,
    admin_key: str,
    operator_key: str | None,
    expected_groups: dict[str, int],
    check_nginx: bool,
    requester=http_request,
    llm_deployment: Path | None = None,
    llm_calls: list[str] | None = None,
) -> dict:
    public_base = public_base_url.rstrip("/")
    loopback_base = loopback_base_url.rstrip("/")
    failures: list[str] = []

    extra = {}
    if llm_deployment:
        record = json.loads(llm_deployment.read_text())
        release, active = record["release"], record["activation"]
        manifest = release["manifest"]
        extra["target"] = dict(version=manifest["version"], commit=manifest["gitCommit"],
                               archiveSha256=release["sha256"], activatedAt=active["activatedAt"],
                               recoveryPoint=record["chatExternalHost"]["recoveryPoint"], runtimePid=active["runtimePid"])
        llm_checks = active.get("llmChecks")
        if (isinstance(llm_checks, list) and "remote-supply" in llm_checks
                and record["chatExternalHost"].get("authenticationMode") != "provider"):
            failures.append("Expected Provider authentication for external LLM Hosts")
        extra["llm"] = verify_llm(public_base, admin_key, requester, failures,
                                  llm_checks=llm_checks, calls=llm_calls, activated_at=active["activatedAt"])

    # 1. Loopback readiness & Prometheus metrics
    ready_status, ready_body = requester(f"{loopback_base}/actuator/health/readiness")
    ready_ok = ready_status == 200 and '"UP"' in ready_body
    if not ready_ok:
        failures.append(f"loopback readiness failed: HTTP {ready_status}")

    prom_status, prom_body = requester(f"{loopback_base}/actuator/prometheus")
    xa_mass_lines = sum(1 for line in prom_body.splitlines() if line.startswith("xa_mass_"))
    if prom_status != 200 or xa_mass_lines == 0:
        failures.append(f"loopback prometheus failed: HTTP {prom_status}, xa_mass_lines={xa_mass_lines}")

    # 2. Public pages, auth, and retired route boundaries
    page_checks: dict[str, int] = {}
    for route in ("/runtime/workers", "/runtime/tasks", "/storage/tasks", "/batch-checks"):
        code, _, no_store = request_page(requester, public_base + route)
        page_checks[route] = code
        if code != 200 or not no_store:
            failures.append(f"Expected fresh HTML with no-store at {route}, got HTTP {code}")

    pub_prom_code, _ = requester(f"{public_base}/actuator/prometheus")
    if pub_prom_code != 404:
        failures.append(f"public /actuator/prometheus should be 404, got {pub_prom_code}")

    unauth_groups_code, _ = requester(f"{public_base}/api/v1/worker-groups")
    if unauth_groups_code != 401:
        failures.append(f"unauthenticated /api/v1/worker-groups should be 401, got {unauth_groups_code}")

    retired_rpc_code, _ = requester(
        f"{public_base}/api/v1/tasks/probe/rpc:prepare",
        method="POST",
        headers={"Authorization": f"Bearer {admin_key}", "Content-Type": "application/json"},
        body=b"{}",
    )
    if retired_rpc_code != 404:
        failures.append(f"retired rpc:prepare should be 404, got {retired_rpc_code}")

    # 3. WorkerPool observation endpoint (v4.9.0+) auth + payload checks
    unauth_pool_code, _ = requester(f"{public_base}/api/v1/runtime-view/worker-pools/summary")
    if unauth_pool_code != 401:
        failures.append(f"unauthenticated worker-pools/summary should be 401, got {unauth_pool_code}")

    admin_pool_code, admin_pool_body = requester(
        f"{public_base}/api/v1/runtime-view/worker-pools/summary",
        headers={"Authorization": f"Bearer {admin_key}"},
    )
    pool_summary_info: dict = {"status": admin_pool_code}
    if admin_pool_code == 200:
        parsed_pool = json.loads(admin_pool_body)
        pool_summary_info.update(
            {
                "processLocal": parsed_pool.get("processLocal"),
                "poolCount": len(parsed_pool.get("pools", [])),
                "resident": parsed_pool.get("budget", {}).get("resident"),
                "containsExpectedScore": "expectedScore" in admin_pool_body,
            }
        )
        if parsed_pool.get("processLocal") is not True or "expectedScore" in admin_pool_body:
            failures.append("worker-pools/summary violated processLocal or score opacity contract")
    else:
        failures.append(f"admin worker-pools/summary failed: HTTP {admin_pool_code}")

    operator_pool_code: int | None = None
    if operator_key:
        operator_pool_code, _ = requester(
            f"{public_base}/api/v1/runtime-view/worker-pools/summary",
            headers={"Authorization": f"Bearer {operator_key}"},
        )
        if operator_pool_code != 403:
            failures.append(f"operator worker-pools/summary should be 403, got {operator_pool_code}")

    # 4. Standing WorkerGroup convergence via GET /api/v1/worker-groups
    fleet_report: dict[str, dict] = {}
    if expected_groups:
        groups_code, groups_body = requester(
            f"{public_base}/api/v1/worker-groups?limit=100",
            headers={"Authorization": f"Bearer {admin_key}"},
        )
        if groups_code != 200:
            failures.append(f"admin GET /api/v1/worker-groups failed: HTTP {groups_code}")
        else:
            parsed_groups = json.loads(groups_body)
            raw_groups = parsed_groups.get("groups") or parsed_groups.get("items") or []
            items = {
                item["workerGroupId"]: item
                for item in raw_groups
                if "workerGroupId" in item
            }
            for group_id, min_hot in expected_groups.items():
                entry = items.get(group_id)
                counts = (entry or {}).get("workerCounts") or (entry or {}).get("counts") or {}
                active_hot = int(counts.get("activeHot", 0))
                fleet_report[group_id] = {
                    "present": entry is not None,
                    "activeHot": active_hot,
                    "minExpected": min_hot,
                    "ok": entry is not None and active_hot >= min_hot,
                }
                if not fleet_report[group_id]["ok"]:
                    failures.append(
                        f"standing group {group_id} activeHot={active_hot} < expected {min_hot}"
                    )

    postgres = xa_mass_db.check()
    if not postgres["running"]:
        failures.append("PostgreSQL deployment is not marked running")

    # 6. Optional nginx -t warning check
    nginx_result = None
    if check_nginx:
        proc = subprocess.run(
            ["/usr/sbin/nginx", "-t", "-g", "user www-data;"],
            capture_output=True,
            text=True,
        )
        warn_count = sum(1 for line in proc.stderr.splitlines() if "[warn]" in line.lower())
        nginx_result = {"exitCode": proc.returncode, "warnings": warn_count, "ok": proc.returncode == 0 and warn_count == 0}
        if not nginx_result["ok"]:
            failures.append(f"nginx -t failed or emitted warnings: exit={proc.returncode}, warnings={warn_count}")

    return {
        **extra,
        "verifiedAt": utc_now(),
        "passed": len(failures) == 0,
        "failures": failures,
        "loopback": {
            "readinessStatus": ready_status,
            "prometheusStatus": prom_status,
            "prometheusXaMassLines": xa_mass_lines,
        },
        "public": {
            "pages": page_checks,
            "publicPrometheus": pub_prom_code,
            "unauthWorkerGroups": unauth_groups_code,
            "retiredRpcPrepare": retired_rpc_code,
            "unauthWorkerPoolsSummary": unauth_pool_code,
            "operatorWorkerPoolsSummary": operator_pool_code,
            "adminWorkerPoolsSummary": pool_summary_info,
        },
        "standingFleet": fleet_report,
        "postgresql": postgres,
        "nginx": nginx_result,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--public-base-url", default="https://staging.xamass.net")
    parser.add_argument("--loopback-base-url", default="http://127.0.0.1:18182")
    parser.add_argument("--admin-key-file", type=Path, required=True)
    parser.add_argument("--operator-key-file", type=Path, default=None)
    parser.add_argument(
        "--expect-group",
        action="append",
        default=[],
        help="Standing group activeHot lower bound, e.g. persistent-workers=1000",
    )
    parser.add_argument("--check-nginx", action="store_true")
    parser.add_argument("--llm-deployment", type=Path, help="Verify both sites and LLM reads against this deployment.json")
    parser.add_argument("--llm-calls", nargs=2, metavar=("NATIVE_ID", "PLAYGROUND_ID"),
                        help="Two successful calls from one ordinary member and personal Key after activation")
    args = parser.parse_args(argv)
    if bool(args.llm_deployment) != bool(args.llm_calls):
        parser.error("--llm-deployment and --llm-calls must be supplied together")

    report = verify_upgrade(
        public_base_url=args.public_base_url,
        loopback_base_url=args.loopback_base_url,
        admin_key=read_key_file(args.admin_key_file),
        operator_key=read_key_file(args.operator_key_file) if args.operator_key_file else None,
        expected_groups=parse_expected_groups(args.expect_group),
        check_nginx=args.check_nginx,
        llm_deployment=args.llm_deployment,
        llm_calls=args.llm_calls,
    )
    print(json.dumps(report, indent=2, ensure_ascii=False))
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
