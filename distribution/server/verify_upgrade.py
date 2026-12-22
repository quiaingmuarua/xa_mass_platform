#!/usr/bin/env python3
"""Read-only post-upgrade verification smoke tool for XA Mass Release Preview.

Checks loopback health/metrics, SQLite quick_check, public HTTPS page/auth boundaries,
WorkerPool observation endpoint, Nginx config warnings, and standing WorkerGroup readiness,
emitting one structured JSON evidence report without ever printing access keys.
"""
from __future__ import annotations

import argparse
from contextlib import closing
from datetime import datetime, timezone
import json
from pathlib import Path
import re
import sqlite3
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


def read_key_file(path: Path) -> str:
    value = path.read_text(encoding="utf-8").strip()
    if not value:
        raise ValueError(f"Access key file is empty: {path}")
    return value


def check_sqlite(path: Path) -> dict:
    uri = path.resolve().as_uri() + "?mode=ro"
    with closing(sqlite3.connect(uri, uri=True)) as conn:
        quick = conn.execute("PRAGMA quick_check").fetchone()
        mode = conn.execute("PRAGMA journal_mode").fetchone()
    status = str(quick[0]) if quick else "empty"
    return {
        "path": path.as_posix(),
        "quickCheck": status,
        "journalMode": str(mode[0]) if mode else None,
        "ok": status == "ok",
    }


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


def verify_llm(base, admin_key, requester, failures):
    """Read application boundaries without submitting an Item or returning user data."""
    initial = len(failures)
    scripts = {}
    pages = ("/", "/llm/", "/llm/login", "/llm/playground", "/llm/usage", "/llm/guide", "/llm/keys", "/llm/members",
             "/llm/providers?tab=overview", "/llm/providers?tab=instances", "/llm/providers?tab=hosts",
             "/llm/scheduling", "/llm/scheduling?tab=traces", "/llm/configuration")
    for route in pages:
        code, html = requester(base + route)
        title = "XA Mass · Worker Runtime" if route == "/" else "XA LLM"
        entry = re.search(r'<script\b[^>]*\bsrc="(/static/js/[\w.-]+\.js)"', html)
        if code != 200 or f"<title>{title}</title>" not in html or not entry:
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

    def catalog(obj):
        # Retained Basic Hosts use platform authentication for external inference.
        # The catalog omits the flag when personal consumption is disabled.
        if obj.get("consumptionEnabled", False) is not False:
            failures.append("Expected platform authentication for the retained Basic Host upgrade")
        return obj.get("enabled") is True and isinstance(obj.get("models"), list)

    checks = {
        "/me": lambda obj: bool(obj.get("userId")),
        "/llm/catalog": catalog,
        "/llm/v1/models": lambda obj: isinstance(obj.get("data"), list),
        "/llm/usage": lambda obj: obj.get("scope") == "me" and obj.get("enabled") is True,
        "/llm/configuration?include=supply": configuration,
        "/llm/supply/hosts": lambda obj: obj.get("enabled") is False and obj.get("managers") == [],
    }
    for route, valid in checks.items():
        url = base + "/api/v1" + route
        if requester(url)[0] != 401:
            failures.append(f"Unexpected unauthenticated response at {route}")
        metadata = {}
        status, body = requester(url, headers={"Authorization": f"Bearer {admin_key}"}, response_headers=metadata)
        try:
            obj = json.loads(body)
        except ValueError:
            obj = None
        if status != 200 or not isinstance(obj, dict) or not valid(obj):
            failures.append(f"Invalid authenticated response at {route}")
        if (route in ("/llm/usage", "/llm/configuration?include=supply", "/llm/supply/hosts")
                and "no-store" not in metadata.get("cache-control", "").lower()):
            failures.append(f"Expected no-store at {route}")
    return {"passed": len(failures) == initial, "pages": list(pages), "reads": list(checks), **limits}


def verify_upgrade(
    *,
    public_base_url: str,
    loopback_base_url: str,
    admin_key: str,
    operator_key: str | None,
    sqlite_paths: list[Path],
    expected_groups: dict[str, int],
    check_nginx: bool,
    requester=http_request,
    llm_deployment: Path | None = None,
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
        extra["llm"] = verify_llm(public_base, admin_key, requester, failures)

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
        code, _ = requester(f"{public_base}{route}")
        page_checks[route] = code
        if code != 200:
            failures.append(f"public page {route} returned HTTP {code}")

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

    # 5. SQLite quick_check
    sqlite_results = {}
    for db_path in sqlite_paths:
        if db_path.is_file():
            res = check_sqlite(db_path)
            sqlite_results[db_path.name] = res
            if not res["ok"]:
                failures.append(f"SQLite quick_check failed for {db_path}: {res['quickCheck']}")
        else:
            failures.append(f"Missing SQLite file: {db_path.name}")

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
        "sqlite": sqlite_results,
        "nginx": nginx_result,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--public-base-url", default="https://staging.xamass.net")
    parser.add_argument("--loopback-base-url", default="http://127.0.0.1:18182")
    parser.add_argument("--admin-key-file", type=Path, required=True)
    parser.add_argument("--operator-key-file", type=Path, default=None)
    parser.add_argument(
        "--sqlite",
        type=Path,
        action="append",
        default=[],
        help="SQLite file to verify with PRAGMA quick_check (repeatable)",
    )
    parser.add_argument(
        "--expect-group",
        action="append",
        default=[],
        help="Standing group activeHot lower bound, e.g. persistent-workers=1000",
    )
    parser.add_argument("--check-nginx", action="store_true")
    parser.add_argument("--llm-deployment", type=Path, help="Verify both sites and LLM reads against this deployment.json")
    args = parser.parse_args(argv)

    report = verify_upgrade(
        public_base_url=args.public_base_url,
        loopback_base_url=args.loopback_base_url,
        admin_key=read_key_file(args.admin_key_file),
        operator_key=read_key_file(args.operator_key_file) if args.operator_key_file else None,
        sqlite_paths=args.sqlite,
        expected_groups=parse_expected_groups(args.expect_group),
        check_nginx=args.check_nginx,
        llm_deployment=args.llm_deployment,
    )
    print(json.dumps(report, indent=2, ensure_ascii=False))
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
