"""Aggregate-only checks on the disposable database, outside the measured intervals."""
import json
import os
from pathlib import Path
import time

from archives import require


def storage(run):
    health = run.management.http(run.url, "/api/v1/llm/usage/storage")
    require(health["enabled"], "Usage must be enabled")
    return health


def process_seconds(pg):
    # Only the postmaster and its own live children. Short-lived backends can be missed.
    pid = int((pg.data / "postmaster.pid").read_text().splitlines()[0])
    pids = [pid, *map(int, Path(f"/proc/{pid}/task/{pid}/children").read_text().split())]
    cpu = {}
    for child in pids:
        try:
            fields = Path(f"/proc/{child}/stat").read_text().rsplit(")", 1)[1].split()
        except (FileNotFoundError, ProcessLookupError):
            continue
        if child == pid or int(fields[1]) == pid:
            cpu[child, fields[19]] = (int(fields[11]) + int(fields[12])) / os.sysconf("SC_CLK_TCK")
    return cpu


def postgres_memory(pids):
    # RSS would count the same shared buffers once per process. PSS is optional on restricted hosts.
    try:
        total = 0
        for pid, _ in pids:
            lines = Path(f"/proc/{pid}/smaps_rollup").read_text().splitlines()
            total += int(next(line.split()[1] for line in lines if line.startswith("Pss:")))
        return total
    except (OSError, StopIteration):
        return None


def threads(pid):
    # Linux comm truncates names at 15 bytes. Sample twice, outside load generation.
    counters = {}
    for path in Path(f"/proc/{pid}/task").glob("*/stat"):
        try:
            name, _, tail = path.read_text().rpartition(")")
        except (FileNotFoundError, ProcessLookupError):
            continue
        role = {"xa-llm-usage": "writer", "xa-llm-usage-da": "rollup"}.get(name.partition("(")[2])
        if role:
            fields = tail.split()
            require(role not in counters, "Duplicate Usage thread")
            counters[role] = (path.parent.name, int(fields[11]) + int(fields[12]))
    require(set(counters) == {"writer", "rollup"}, "Missing Usage threads")
    return counters


def mark(run):
    storage(run)
    pg = run.postgres
    wal = int(pg.sql("SELECT pg_wal_lsn_diff(pg_current_wal_lsn(), '0/0')::bigint"))
    return time.monotonic(), wal, process_seconds(pg), threads(run.process.pid)


# One snapshot after the last call. Failed and interrupted calls never enter the success sums.
TOTALS = """
SELECT json_build_object(
    'calls', count(*), 'uniqueCalls', count(DISTINCT call_id), 'latest', coalesce(max(seq), 0),
    'verified', count(*) FILTER (WHERE verified),
    'completed', count(*) FILTER (WHERE outcome = 'completed'),
    'terminal', count(*) FILTER (WHERE outcome = 'completed' AND verified AND terminal AND native_stop
                                AND NOT write_failed),
    'successfulTokens', coalesce(sum(coalesce(input,0)+coalesce(output,0)+coalesce(cache_read,0)
                                +coalesce(cache_write,0)) FILTER (WHERE outcome = 'completed'), 0),
    'sessionLimit', count(*) FILTER (WHERE reason = 'session_limit'),
    'bufferLimit', count(*) FILTER (WHERE reason = 'buffer_limit'),
    'bindingTimeout', count(*) FILTER (WHERE reason = 'binding'),
    'dayCalls', (SELECT coalesce(sum(requests),0) FROM llm.usage_user_day),
    'dayCompleted', (SELECT coalesce(sum(completed),0) FROM llm.usage_user_day),
    'dayTokens', (SELECT coalesce(sum(tokens),0) FROM llm.usage_user_day),
    'through', (SELECT applied FROM llm.usage_rollup_state WHERE singleton),
    'wal', pg_wal_lsn_diff(pg_current_wal_lsn(), '0/0')::bigint
) FROM llm.usage_calls
"""


def wait_for_rollup(run):
    deadline = time.monotonic() + 15
    while True:
        state = storage(run)
        ready = state["status"] == "ready" and state["rollup"]["status"] == "ready"
        if state["dropped"] or (not state["pending"] and ready) or time.monotonic() >= deadline:
            return state, ready
        time.sleep(.25)


def observed(run):
    # Use the application boundary. A disconnected client may leave no Nginx upstream status.
    page = run.management.http(run.url, "/api/v1/llm/usage?scope=global&limit=1")
    require(page["enabled"] and page["scope"] == "global", "Missing live Gateway counts")
    live = page["summary"]
    require(live["active"] == 0 and live["started"] == live["finished"] and not live["tokenOverflows"],
            "Incomplete live Gateway accounting")
    return dict(finished=live["finished"], completed=live["outcomes"]["completed"], verified=live["verified"],
                successfulTokens=sum(live["tokens"][k]["total"]
                                     for k in ("input", "output", "cacheRead", "cacheCreation")))


def drained(run, start):
    began, wal, before, workers = start
    live = observed(run)
    state, ready = wait_for_rollup(run)
    after = threads(run.process.pid)
    require(all(workers[k][0] == after[k][0] for k in workers), "Usage thread restarted")
    cpu = process_seconds(run.postgres)
    elapsed = time.monotonic() - began
    data = json.loads(run.postgres.sql(TOTALS))
    data.update(observed=live, enabled=state["enabled"], ready=ready, pending=state["pending"], dropped=state["dropped"],
                gap=state.get("gapFrom") is not None or state.get("gapTo") is not None,
                threadCpuSeconds={k: (after[k][1] - workers[k][1]) / os.sysconf("SC_CLK_TCK")
                                  for k in workers},
                postgresPssKiB=postgres_memory(cpu), usageRelationBytes=state.get("bytes"),
                walBytes=data.pop("wal") - wal, observationSeconds=round(elapsed, 3),
                postgresCpuSeconds=round(sum(max(0, t-before.get(k, 0)) for k, t in cpu.items()), 3))
    return data
