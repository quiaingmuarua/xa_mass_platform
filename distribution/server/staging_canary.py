"""Hourly public-internet staging canary for Release Preview (pure Python stdlib)."""
from __future__ import annotations

import argparse
import csv
from datetime import datetime, timezone
import hashlib
import io
import json
import os
from pathlib import Path
import time
import urllib.error
import urllib.request
import uuid

ALLOWED_REQUIRED_ROLES = ("operator", "admin", "any")
HOT_SCHEDULING_STATES = frozenset({"held-hot", "hot-score-overdue"})
WORKER_PREVIEW_LIMIT = 1000
SCHEDULING_OBSERVE_BATCH_SIZE = 100


def require(condition: bool, message: str) -> None:
    if not condition:
        raise AssertionError(message)


def validate_args(args: argparse.Namespace) -> None:
    if not args.runtime_url or not (
        args.runtime_url.startswith("https://") or args.runtime_url.startswith("http://")
    ):
        raise ValueError("--runtime-url must be an absolute HTTP(S) URL")
    if not args.access_key_env or not args.access_key_env.strip():
        raise ValueError("--access-key-env must be non-blank")
    if args.require_role not in ALLOWED_REQUIRED_ROLES:
        raise ValueError(f"--require-role must be one of {ALLOWED_REQUIRED_ROLES}")
    if not args.rpc_task_id or not args.rpc_task_id.strip():
        raise ValueError("--rpc-task-id (or STAGING_CANARY_RPC_TASK_ID) must be non-blank")
    if not args.batch_check_id or not args.batch_check_id.strip():
        raise ValueError("--batch-check-id must be non-blank")
    if not 1 <= args.batch_checks_seeds <= 10000:
        raise ValueError("--batch-checks-seeds must be in 1..10000")
    if not 1 <= args.rpc_items <= 100:
        raise ValueError("--rpc-items must be in 1..100")
    if not 1 <= args.rpc_rounds <= 20:
        raise ValueError("--rpc-rounds must be in 1..20")
    if args.min_persistent_hot < 0 or args.min_staging_java_hot < 0:
        raise ValueError("minimum activeHot thresholds must be non-negative")
    if args.timeout_seconds < 15:
        raise ValueError("--timeout-seconds must be >= 15")


def load_access_key(env_name: str, environ: dict[str, str] | None = None) -> str:
    source = os.environ if environ is None else environ
    value = source.get(env_name, "").strip()
    if not value:
        raise ValueError(f"Required access key environment variable {env_name} is missing or blank")
    return value


def build_canary_seeds(run_tag: str, count: int) -> list[str]:
    fixed = [
        f"canary-{run_tag}-ascii",
        f"canary-{run_tag}-中文UTF8",
        f"canary-{run_tag}-xa-mass",
    ]
    if count <= len(fixed):
        return fixed[:count]
    return fixed + [f"canary-{run_tag}-seed-{i:04d}" for i in range(count - len(fixed))]


def build_rpc_seeds(run_tag: str, count: int) -> list[str]:
    fixed = [
        f"rpc-{run_tag}-alpha",
        f"rpc-{run_tag}-中文校验",
    ]
    if count <= len(fixed):
        return fixed[:count]
    return fixed + [f"rpc-{run_tag}-item-{i:03d}" for i in range(count - len(fixed))]


class StagingClient:
    """Minimal pure-stdlib JSON/text HTTP client; never logs credentials."""

    def __init__(self, base_url: str, access_key: str, *, opener=None) -> None:
        self.base_url = base_url.rstrip("/")
        self._headers = {"Authorization": f"Bearer {access_key}"}
        self._opener = opener or urllib.request.urlopen

    def request_json(
        self,
        method: str,
        path: str,
        body=None,
        *,
        timeout: int = 30,
    ):
        headers = dict(self._headers)
        data = None
        if body is not None:
            headers["Content-Type"] = "application/json"
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        req = urllib.request.Request(self.base_url + path, data=data, headers=headers, method=method)
        with self._opener(req, timeout=timeout) as response:
            return json.loads(response.read().decode("utf-8"))

    def post_text_json(self, path: str, text: str, *, timeout: int = 60):
        headers = {**self._headers, "Content-Type": "text/plain;charset=UTF-8"}
        req = urllib.request.Request(
            self.base_url + path,
            data=text.encode("utf-8"),
            headers=headers,
            method="POST",
        )
        with self._opener(req, timeout=timeout) as response:
            return json.loads(response.read().decode("utf-8"))

    def export_csv(self, path: str, *, timeout: int = 60) -> tuple[int, list[str], list[list[str]]]:
        req = urllib.request.Request(self.base_url + path, headers=dict(self._headers), method="POST")
        with self._opener(req, timeout=timeout) as response:
            declared = int(response.headers["X-Export-Count"])
            body_text = response.read().decode("utf-8-sig")
        rows = list(csv.reader(io.StringIO(body_text)))
        require(bool(rows), f"Empty CSV export from {path}")
        header, body = rows[0], rows[1:]
        require(declared == len(body), f"CSV X-Export-Count ({declared}) != row count ({len(body)}) for {path}")
        return declared, header, body


def observe_group_fleet(client: StagingClient, worker_group_id: str) -> dict:
    """Observe standing Worker states using operator-accessible Runtime View APIs (no admin role)."""
    preview = client.request_json(
        "POST",
        f"/api/v1/runtime-view/worker-groups/{worker_group_id}/workers:preview",
        WORKER_PREVIEW_LIMIT,
    )
    workers = preview.get("workers", [])
    worker_ids = [w["workerId"] for w in workers]
    counts = {
        "total": preview.get("sampledCount", len(worker_ids)),
        "activeHot": 0,
        "paused": 0,
        "recovery": 0,
        "cold": 0,
        "missing": 0,
        "unreadable": preview.get("unreadableCount", 0),
    }
    for offset in range(0, len(worker_ids), SCHEDULING_OBSERVE_BATCH_SIZE):
        batch = worker_ids[offset : offset + SCHEDULING_OBSERVE_BATCH_SIZE]
        observed = client.request_json(
            "POST",
            f"/api/v1/runtime-view/worker-groups/{worker_group_id}/workers:scheduling-observe",
            batch,
        )
        states_by_id = observed.get("statesByWorkerId", {})
        for worker_id in batch:
            state = states_by_id.get(worker_id, "missing")
            if state in HOT_SCHEDULING_STATES:
                counts["activeHot"] += 1
            elif state in ("paused", "recovery", "cold", "missing"):
                counts[state] += 1
            else:
                counts["missing"] += 1
    return counts


def render_markdown_summary(report: dict) -> str:
    status = "PASS" if report.get("passed") else "FAIL"
    caller = report.get("caller", {})
    caller_desc = (
        f"`{caller.get('userId')}` (`{caller.get('role')}`)"
        if caller.get("userId")
        else "`unknown`"
    )
    lines = [
        "# Staging Hourly Canary Summary",
        "",
        f"- **Result**: **{status}**",
        f"- **Target**: `{report.get('runtimeUrl')}`",
        f"- **Caller**: {caller_desc}",
        f"- **Run Tag (UTC)**: `{report.get('runTag')}`",
        f"- **Total Elapsed**: `{report.get('elapsedSeconds')} s`",
        "",
        "## Checks",
        "",
        "| Check | Status | Details |",
        "| --- | --- | --- |",
    ]
    checks = report.get("checks", {})
    if "fleet" in checks:
        f = checks["fleet"]
        pw = f.get("persistent-workers", {})
        sj = f.get("staging-java-workers", {})
        lines.append(
            f"| Standing Fleet | {'PASS' if f.get('passed') else 'FAIL'} | "
            f"`persistent-workers`: {pw.get('activeHot')}/{pw.get('total')} activeHot "
            f"(min {f.get('minPersistentHot')}); "
            f"`staging-java-workers`: {sj.get('activeHot')}/{sj.get('total')} activeHot "
            f"(min {f.get('minStagingJavaHot')}) |"
        )
    if "rpc" in checks:
        r = checks["rpc"]
        lines.append(
            f"| Public RPC (`persistent-workers`) | {'PASS' if r.get('passed') else 'FAIL'} | "
            f"`{r.get('verified')}/{r.get('items')}` UTF-8 MD5 across `{r.get('rounds', 1)}` round(s) "
            f"(total `{r.get('latencyMillis')} ms`, max round `{r.get('maxRoundLatencyMillis', r.get('latencyMillis'))} ms`) |"
        )
    if "batchChecks" in checks:
        a = checks["batchChecks"]
        exp = a.get("exports", {})
        lines.append(
            f"| Batch Checks (`{a.get('checkId')}`) | {'PASS' if a.get('passed') else 'FAIL'} | "
            f"`{a.get('succeeded')}/{a.get('seeds')}` ok in `{a.get('executionSeconds')} s` "
            f"(CSV all={exp.get('all')}, matched={exp.get('matched')}, unmatched={exp.get('unmatched')}, "
            f"100% hashlib verified, credits remaining=`{a.get('creditsRemaining')}`, taskId=`{a.get('taskId')}`) |"
        )
    if report.get("failure"):
        lines.extend(["", "## Failure", "", f"```text\n{report['failure']}\n```"])
    lines.append("")
    return "\n".join(lines)


def execute_canary(
    args: argparse.Namespace,
    *,
    client: StagingClient | None = None,
    sleep_fn=time.sleep,
    clock_fn=time.monotonic,
    now_utc_fn=None,
) -> dict:
    validate_args(args)
    if client is None:
        key = load_access_key(args.access_key_env)
        client = StagingClient(args.runtime_url, key)
    now_utc = (now_utc_fn or (lambda: datetime.now(timezone.utc)))()
    run_tag = now_utc.strftime("%Y%m%dT%H%MZ")
    started = clock_fn()

    report: dict = {
        "passed": False,
        "runtimeUrl": args.runtime_url.rstrip("/"),
        "runTag": run_tag,
        "checks": {},
    }

    try:
        # 0. Caller Identity & Least-Privilege Role Verification
        me = client.request_json("GET", "/api/v1/me")
        caller_user_id = me["userId"]
        role_info = me.get("role")
        caller_role = role_info["id"] if isinstance(role_info, dict) else str(role_info)
        caller_projects = list(me.get("projectIds", []))
        report["caller"] = {
            "userId": caller_user_id,
            "role": caller_role,
            "projectIds": caller_projects,
        }
        if args.require_role != "any":
            require(
                caller_role == args.require_role,
                f"Expected caller role '{args.require_role}', got '{caller_role}' (userId={caller_user_id})",
            )

        # 1. Standing Fleet Health Check (operator-accessible Runtime View APIs; zero admin calls)
        pw_counts = observe_group_fleet(client, "persistent-workers")
        sj_counts = observe_group_fleet(client, "staging-java-workers")
        fleet_report = {
            "passed": False,
            "persistent-workers": pw_counts,
            "staging-java-workers": sj_counts,
            "minPersistentHot": args.min_persistent_hot,
            "minStagingJavaHot": args.min_staging_java_hot,
        }
        report["checks"]["fleet"] = fleet_report
        require(
            pw_counts["activeHot"] >= args.min_persistent_hot,
            f"persistent-workers activeHot {pw_counts['activeHot']} < {args.min_persistent_hot}",
        )
        require(
            sj_counts["activeHot"] >= args.min_staging_java_hot,
            f"staging-java-workers activeHot {sj_counts['activeHot']} < {args.min_staging_java_hot}",
        )
        fleet_report["passed"] = True

        # 2. Public-Internet RPC MD5 Canary on persistent-workers (caller-owned RPC channel)
        total_rpc_items = 0
        verified_rpc = 0
        round_latencies: list[float] = []
        rpc_total_t0 = clock_fn()
        for round_idx in range(args.rpc_rounds):
            round_tag = f"{run_tag}-r{round_idx + 1}"
            rpc_seeds = build_rpc_seeds(round_tag, args.rpc_items)
            rpc_items = [
                {
                    "messageId": f"canary-{round_tag}-{i:03d}-{uuid.uuid4().hex[:8]}",
                    "eventCode": "extension.worker.string.md5",
                    "payload": {"value": seed},
                    "workerSelector": {"executorName": "worker.any", "input": {}},
                }
                for i, seed in enumerate(rpc_seeds)
            ]
            round_t0 = clock_fn()
            rpc_resp = client.request_json(
                "POST",
                f"/api/v1/tasks/{args.rpc_task_id}/items:call",
                {"items": rpc_items, "waitTimeoutMillis": 30_000},
                timeout=45,
            )
            round_latencies.append(round((clock_fn() - round_t0) * 1000, 1))
            total_rpc_items += len(rpc_items)
            for item, seed in zip(rpc_items, rpc_seeds):
                entry = rpc_resp.get(item["messageId"])
                require(entry is not None and entry.get("status") == "succeeded", f"RPC item failed: {item['messageId']}")
                raw_payload = entry.get("opaqueResultPayload") or entry.get("resultPayload") or entry.get("content")
                parsed = json.loads(raw_payload) if isinstance(raw_payload, str) else raw_payload
                expected = hashlib.md5(seed.encode("utf-8")).hexdigest()
                require(
                    isinstance(parsed, dict) and parsed.get("valid") is True and parsed.get("md5") == expected,
                    f"RPC MD5 digest mismatch for {item['messageId']}",
                )
                verified_rpc += 1
        rpc_ms = round((clock_fn() - rpc_total_t0) * 1000, 1)
        report["checks"]["rpc"] = {
            "passed": True,
            "taskId": args.rpc_task_id,
            "rounds": args.rpc_rounds,
            "itemsPerRound": args.rpc_items,
            "items": total_rpc_items,
            "verified": verified_rpc,
            "latencyMillis": rpc_ms,
            "roundLatenciesMillis": round_latencies,
            "maxRoundLatencyMillis": max(round_latencies),
        }

        # 3. Public-Internet Batch Checks Canary (pre-funded operator budget; zero admin self-funding)
        seeds = build_canary_seeds(run_tag, args.batch_checks_seeds)
        request_id = f"hourly-canary-{run_tag}-{uuid.uuid4().hex[:8]}"
        created = client.request_json(
            "POST",
            "/api/v1/batch-checks/tasks",
            {"requestId": request_id, "checkId": args.batch_check_id},
        )
        task_id = created["taskId"]
        route = f"/api/v1/batch-checks/tasks/{task_id}"
        detail = client.request_json("GET", f"/api/v1/projects/batch-checks/tasks/{task_id}")
        owner_user_id = detail["task"]["metadata"]["userId"]
        require(
            owner_user_id == caller_user_id,
            f"Batch Checks task owner '{owner_user_id}' != authenticated caller '{caller_user_id}'",
        )

        import_t0 = clock_fn()
        receipt = client.post_text_json(route + "/seeds:import", "\n".join(seeds))
        import_seconds = round(clock_fn() - import_t0, 3)
        require(
            receipt["uniqueCount"] == len(seeds) and receipt["addedCount"] == receipt["itemCount"],
            f"Batch Checks import receipt mismatch: {receipt}",
        )
        item_count = receipt["itemCount"]

        quote = client.request_json("GET", route + "/credits")
        require(quote["seedCount"] == len(seeds) and quote["itemCount"] == item_count, f"Quote mismatch: {quote}")
        balance_before = client.request_json("GET", f"/api/v1/users/{owner_user_id}/credits")["balance"]
        require(
            balance_before >= quote["amount"],
            f"Insufficient credits for operator '{owner_user_id}': balance={balance_before} < required={quote['amount']}; "
            "admin credit top-up required",
        )

        exec_t0 = clock_fn()
        client.request_json(
            "POST",
            f"/api/v1/tasks/{task_id}/approve",
            {
                "expectedItemCount": item_count,
                "credits": {
                    "requestId": str(uuid.uuid4()),
                    "expectedSeedCount": quote["seedCount"],
                    "expectedAmount": quote["amount"],
                },
            },
        )

        deadline = clock_fn() + args.timeout_seconds
        succeeded = failed = active = 0
        while clock_fn() < deadline:
            stats = client.request_json("POST", "/api/v1/projects/batch-checks/tasks:stats", [task_id])[task_id]
            by_tag = stats["countsByTag"]
            active = by_tag["1"]
            failed = by_tag["5"]
            succeeded = sum(by_tag[str(t)] for t in range(6, 10))
            if active == 0 and succeeded + failed == item_count:
                state_view = client.request_json("GET", f"/api/v1/projects/batch-checks/tasks/{task_id}")
                if state_view["scoreBand"] == "terminal":
                    break
            sleep_fn(1.0)
        else:
            raise AssertionError(
                f"Timed out waiting for batch-checks task {task_id}: active={active}, succeeded={succeeded}, failed={failed}"
            )
        exec_seconds = round(clock_fn() - exec_t0, 2)
        require(failed == 0 and succeeded == item_count, f"Batch Checks task failed: succeeded={succeeded}, failed={failed}")

        all_cnt, header, all_rows = client.export_csv(route + "/results:export?filter=all")
        matched_cnt, _, _ = client.export_csv(route + "/results:export?filter=matched")
        unmatched_cnt, _, _ = client.export_csv(route + "/results:export?filter=unmatched")
        require(all_cnt == len(seeds) and matched_cnt + unmatched_cnt == all_cnt, "Batch Checks CSV export count mismatch")
        require(header[-1] == "MD5 摘要", f"Unexpected MD5 CSV header: {header}")

        expected_digests = {s: hashlib.md5(s.encode("utf-8")).hexdigest() for s in seeds}
        seen = set()
        for row in all_rows:
            seed_val = row[0]
            require(seed_val in expected_digests and seed_val not in seen, f"Unexpected or duplicate seed in CSV: {seed_val}")
            seen.add(seed_val)
            digest = expected_digests[seed_val]
            require(row[-1] == digest and (row[1] == "满足") == digest.startswith("0"), f"MD5 CSV oracle mismatch for {seed_val}")
        require(len(seen) == len(seeds), "CSV export missing seeds")

        balance_after = client.request_json("GET", f"/api/v1/users/{owner_user_id}/credits")["balance"]
        report["checks"]["batchChecks"] = {
            "passed": True,
            "checkId": args.batch_check_id,
            "taskId": task_id,
            "ownerUserId": owner_user_id,
            "seeds": len(seeds),
            "items": item_count,
            "succeeded": succeeded,
            "failed": failed,
            "creditsBefore": balance_before,
            "creditsCharged": quote["amount"],
            "creditsRemaining": balance_after,
            "importSeconds": import_seconds,
            "executionSeconds": exec_seconds,
            "exports": {"all": all_cnt, "matched": matched_cnt, "unmatched": unmatched_cnt},
            "fullHashlibVerified": True,
        }
        report["passed"] = True
    except Exception as error:
        report["passed"] = False
        report["failureType"] = type(error).__name__
        report["failure"] = str(error)
        raise
    finally:
        report["elapsedSeconds"] = round(clock_fn() - started, 2)
        if args.output is not None:
            args.output.mkdir(parents=True, exist_ok=True)
            (args.output / "summary.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
            (args.output / "summary.md").write_text(render_markdown_summary(report), encoding="utf-8")
    return report


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--runtime-url", default=os.environ.get("RUNTIME_API_URL", "https://staging.xamass.net"))
    parser.add_argument("--access-key-env", default="STAGING_CANARY_ACCESS_KEY")
    parser.add_argument("--require-role", default="operator", choices=ALLOWED_REQUIRED_ROLES)
    parser.add_argument("--rpc-task-id", default=os.environ.get("STAGING_CANARY_RPC_TASK_ID", ""))
    parser.add_argument("--batch-check-id", default="staging-md5-prefix")
    parser.add_argument("--batch-checks-seeds", type=int, default=1000)
    parser.add_argument("--rpc-items", type=int, default=100)
    parser.add_argument("--rpc-rounds", type=int, default=3)
    parser.add_argument("--min-persistent-hot", type=int, default=950)
    parser.add_argument("--min-staging-java-hot", type=int, default=190)
    parser.add_argument("--timeout-seconds", type=int, default=180)
    parser.add_argument("--output", type=Path)
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    report = execute_canary(args)
    print(json.dumps(report, indent=2), flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
