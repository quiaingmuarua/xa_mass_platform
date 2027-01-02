"""Opt-in, synthetic V8 to current Usage study. Requires a private loopback namespace."""

from argparse import ArgumentParser, Namespace
from collections import defaultdict
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, closing
from datetime import datetime, timedelta
from http.client import HTTPSConnection
import json
import hashlib
import secrets
from math import ceil
import os
from pathlib import Path
import shutil
import socket
import subprocess
import tempfile
import time
import threading
from zoneinfo import ZoneInfo

import psutil
from archives import digest, local_receipt, require, verified_runtime
from candidate_host import stop_process
from remote_hosts import API, install, managers_ready
from simulator_proof import Simulator
from standard_runtime import standard_runtime

ZONE = ZoneInfo("Asia/Shanghai")
SEED = Path(__file__).with_suffix(".sql").read_text()
DAYS = 62
LEDGER = "llm.usage_calls"
REPORTS = "llm.usage_user_day"


def record(label, **values):
    print("STUDY", label, json.dumps(values, sort_keys=True), flush=True)


def tls_origin(stack, sim, gate, work):
    # Host traffic must cross a real TLS boundary, with no upstream retries.
    with socket.socket() as port:
        port.bind(("127.0.0.1", 0))
        number = port.getsockname()[1]
    config = work / "origin.conf"
    config.write_text(
        f"""pid {work}/origin.pid;
        error_log stderr;
        events {{}}
        http {{
          access_log off;
          server {{
            listen 127.0.0.1:{number} ssl;
            ssl_certificate {gate.certificate};
            ssl_certificate_key {gate.directory}/server.key;
            location = /v1/messages {{
              proxy_pass {sim.url};
              proxy_next_upstream off;
              proxy_buffering off;
              proxy_http_version 1.1;
            }}
            location / {{ return 404; }}
          }}
        }}"""
    )
    server = subprocess.Popen(["nginx", "-p", str(work), "-c", str(config), "-g", "daemon off; master_process off;"])
    stack.callback(stop_process, server)
    return Namespace(url=f"https://127.0.0.1:{number}")


def sql(pg, query, *, name=None, timeout=1200):
    require(pg.name.startswith("test_"), "Only the private database fixture is accepted")
    result = subprocess.run(
        [
            *pg.prefix,
            pg.bin / "psql",
            "-XAtq",
            "-h",
            pg.root,
            "-p",
            str(pg.port),
            "-U",
            "postgres",
            "-d",
            name or pg.name,
            "-v",
            "ON_ERROR_STOP=1",
        ],
        cwd=pg.root,
        input=query,
        text=True,
        timeout=timeout,
        check=True,
        stdout=subprocess.PIPE,
        env={"PATH": os.environ["PATH"], "LC_ALL": "C"},
    )
    return result.stdout.strip()


def lsn(pg):
    return int(pg.sql("select pg_wal_lsn_diff(pg_current_wal_insert_lsn(),'0/0')"))


def sizes(pg, relation):
    return json.loads(
        sql(
            pg,
            f"""
        SELECT json_build_object('heap',pg_relation_size('{relation}'),
          'total',pg_total_relation_size('{relation}'),
          'indexes',(SELECT json_object_agg(indexrelid::regclass::text,pg_relation_size(indexrelid))
                     FROM pg_index WHERE indrelid='{relation}'::regclass),
          'dead',n_dead_tup,'updates',n_tup_upd,'hot',n_tup_hot_upd,'database',pg_database_size(current_database()))
        FROM pg_stat_user_tables WHERE relid='{relation}'::regclass;""",
        )
    )


def load_window(pg, rate, repeat):
    if not repeat:
        return seed(pg, rate)
    # Only the disposable study cluster, with the Runtime stopped. Reduce repeat WAL
    # amplification from frequent checkpoints without dropping any ledger indexes.
    require(pg.root.parent == Path("/tmp") and pg.root.name.startswith("xa-test-pg-"), "Not the private test cluster")
    require(pg.data == pg.root / "data" and pg.name.startswith("test_"), "Invalid test database")
    original = pg.sql("SHOW max_wal_size").strip()

    def restart(options):
        flags = f"-p {pg.port} -k {pg.root} -h 127.0.0.1 {options}"
        pg._run("pg_ctl", "-D", pg.data, "-l", pg.root / "server.log", "-m", "fast", "-w", "-o", flags, "restart")

    restart("-c max_wal_size=8GB")
    require(pg.sql("SHOW max_wal_size").strip() == "8GB", "Bulk-load checkpoint budget was not applied")
    start = seed(pg, rate)
    restart("")
    require(pg.sql("SHOW max_wal_size").strip() == original, "Checkpoint configuration changed")
    record("loadSettings", loading="8GB", serving=original)
    return start


def seed(pg, rate, *, extra=False):
    day = datetime.now(ZONE).replace(hour=0, minute=0, second=0, microsecond=0)
    start_day = day - timedelta(days=DAYS - 1)
    today = max(1, int((time.time() - day.timestamp() - 60) * 1000))
    before = lsn(pg)
    started = time.monotonic()
    for number in range(61 if extra else 0, DAYS):
        size = min(100_000, rate)
        for offset in range(0, rate, size):
            require(shutil.disk_usage(pg.root).free > 5 * 2**30, "Insufficient disposable cluster space")
            start = number * rate + offset
            sql(
                pg,
                SEED.format(
                    start=start,
                    end=start + size - 1,
                    rate=rate,
                    base=int(start_day.timestamp() * 1000),
                    today=today,
                    prefix="burst" if extra else "base",
                ),
            )
        if number % 5 == 0 or number == 61:
            record(
                "seed",
                day=number + 1,
                rate=rate,
                seconds=round(time.monotonic() - started, 2),
                wal=lsn(pg) - before,
            )
    sql(pg, "ANALYZE llm.usage_calls")
    record("facts", seconds=round(time.monotonic() - started, 2), wal=lsn(pg) - before, **sizes(pg, LEDGER))
    return start_day


def reconcile(pg):
    # Independent formulas over every source row. Compare individual (date, user) groups, not just net USD.
    started = time.monotonic()
    result = sql(
        pg,
        """
        WITH expected AS (
          SELECT (to_timestamp(finished/1000.0) AT TIME ZONE 'Asia/Shanghai')::date report_day,user_id,
               count(*) requests,count(*) FILTER(WHERE outcome='completed') completed,
               count(*) FILTER(WHERE outcome='interrupted') interruptions,
               sum(input) FILTER(WHERE outcome='completed') i, sum(output) FILTER(WHERE outcome='completed') o,
               sum(cache_read) FILTER(WHERE outcome='completed') r,sum(cache_write) FILTER(WHERE outcome='completed') w,
               sum(amount) FILTER(WHERE outcome='completed') standard,
               sum(consumption_amount) FILTER(WHERE outcome='completed') actual,
               sum(consumption_amount) FILTER(WHERE outcome<>'completed') partial,
               sum(amount) FILTER(WHERE outcome<>'completed') partial_standard,
               count(*) FILTER(WHERE consumption_pricing='free' AND outcome='completed') free
          FROM llm.usage_calls GROUP BY 1,2)
        SELECT count(*),sum(e.requests),count(*) FILTER(WHERE
            (e.requests,e.completed,e.interruptions,e.i,e.o,e.r,e.w,e.standard,e.actual,e.partial,e.partial_standard,e.free)
            IS DISTINCT FROM
            (d.requests,d.completed,d.interruptions,d.input,d.output,d.cache_read,d.cache_write,d.dollars,
             d.consumption,d.failed_amount,d.failed_usd,d.free))
        FROM expected e FULL JOIN llm.usage_user_day d USING(report_day,user_id)
    """,
    )
    days, calls, mismatches = map(int, result.split("|"))
    record(
        "reconciled",
        userDays=days,
        calls=calls,
        mismatches=mismatches,
        seconds=round(time.monotonic() - started, 2),
    )
    require(mismatches == 0, "Ledger and daily results differ")
    return calls


def backup(pg, package, work):
    # Exercise the packaged owner checks against an empty target, including the migration identity.
    env = dict(os.environ, **pg.environment(pg.sql("SELECT redis_scope FROM platform.deployment").strip(), "migrator"))
    command = ["python3", "-B", str(package / "tools/xa_mass_db.py")]
    archive = work / "recovery"
    target = pg.name + "_restored"
    started = time.monotonic()
    subprocess.run([*command, "backup", str(archive)], env=env, check=True, stdout=subprocess.DEVNULL, timeout=7200)
    saved = time.monotonic()
    pg.sql("CREATE DATABASE " + target + " OWNER xa_mass_owner", "postgres")
    env["XA_MASS_DATABASE_URL"] += "_restored"
    subprocess.run([*command, "restore", str(archive)], env=env, check=True, stdout=subprocess.DEVNULL, timeout=7200)
    record(
        "recovery",
        backupSeconds=round(saved - started, 3),
        restoreSeconds=round(time.monotonic() - saved, 3),
        bytes=sum(p.stat().st_size for p in archive.iterdir() if p.is_file()),
    )
    for query in (
        "SELECT * FROM llm.usage_rollup_state",
        "SELECT count(*),sum(completed),sum(dollars),sum(consumption) FROM llm.usage_user_day",
        "SELECT count(*),max(seq),sum(input),sum(output),sum(amount),sum(consumption_amount) FROM llm.usage_calls",
    ):
        require(sql(pg, query) == sql(pg, query, name=target), "Recovery mismatch")


def sample(times):
    ordered = sorted(times)
    return dict(
        n=len(ordered),
        **{"p" + str(p): round(ordered[ceil(len(ordered) * p / 100) - 1], 2) for p in (50, 95, 99, 100)},
    )


def issue(api, run, witness):
    group = next(g for g in api.http(run.url, API + "/members/groups") if g["id"] == "lab")
    login = api.http(
        run.url,
        API + "/members",
        dict(
            userId="buyer",
            displayName="Workload",
            groupId="lab",
            agentId="agent1",
            authorization=group["authorization"],
        ),
        expected=201,
    )["accessKey"]
    auth = api.http(run.url, API + "/consumption", key=login)["authorization"]
    entry = api.http(
        run.url,
        API + "/keys",
        dict(name="Synthetic", assignments={"general": "remote-a", "reason": "remote-b"}, authorization=auth),
        key=login,
    )
    witness.add_credentials({"buyer": login, "consumption": entry["token"]})
    return login, entry["token"], entry["key"]["keyId"], auth


def call(connection, member, reviewed):
    _, key, key_id, auth = member
    route = "/v1/messages"
    headers = {
        "Authorization": "Bearer " + key,
        "Content-Type": "application/json",
        "anthropic-version": "2023-06-01",
    }
    if reviewed:
        headers.update({"X-XA-Expected-Key-Id":key_id,"X-XA-Expected-Channel":"remote-a",
                        "X-XA-Expected-Authorization":auth})
    payload = json.dumps(
        dict(model="flash", stream=True, max_tokens=32, messages=[dict(role="user", content="Synthetic benchmark")])
    )
    before = time.monotonic()
    connection.request("POST", API + route, payload, headers)
    response = connection.getresponse()
    require(response.status == 200, f"Unexpected {route} HTTP {response.status}")
    first = terminal = None
    for line in response:
        if line.startswith(b"data:") and b"[DONE]" not in line:
            event = json.loads(line[5:])
            if first is None and event.get("delta", {}).get("text"):
                first = time.monotonic()
            if event.get("type") == "message_stop":
                terminal = True
    require(first and terminal, "Missing first text or client terminal")
    return (first - before) * 1000, (time.monotonic() - before) * 1000


def configure_simulator(sim):
    sim.control("reset")
    for account in ("pro-a", "pro-b"):
        sim.control("behavior", account=account, firstMs=35, intervalMs=10, chunks=3)


def verify_turns(pg, sim, start, n):
    require(sim.control()["stats"]["executed"] == n, "Unexpected simulator call count")
    deadline = time.monotonic() + 5
    while True:
        observed = pg.sql(
            f"""SELECT count(*),count(distinct call_id),count(distinct message_id),
            count(*) FILTER (WHERE outcome='completed' AND verified AND terminal AND native_stop AND worker IS NOT NULL
                            AND input IS NOT NULL AND output IS NOT NULL AND channel='remote-a'),
            count(*) FILTER (WHERE entrypoint='native' AND streaming) FROM llm.usage_calls WHERE seq>{start} AND user_id='buyer'"""
        ).strip()
        if observed == f"{n}|{n}|{n}|{n}|{n}":
            return
        require(time.monotonic() < deadline, "Missing or duplicate durable execution evidence " + observed)
        time.sleep(0.08)


def resources(run):
    pid = int((run.postgres.data / "postmaster.pid").read_text().splitlines()[0])
    java = psutil.Process(run.process.pid)
    procs = [psutil.Process(pid), *psutil.Process(pid).children()]

    def cpu(p):
        t = p.cpu_times()
        return t.user + t.system

    seen = {}
    for p in procs:
        try:
            seen[p.pid] = cpu(p)
        except psutil.NoSuchProcess:
            pass
    gc = subprocess.check_output(["jstat", "-gcutil", str(java.pid)], text=True, timeout=10).splitlines()
    info = dict(zip(gc[0].split(), gc[1].split()))
    io = sql(
        run.postgres,
        "SELECT blks_read, blks_hit, temp_bytes, deadlocks FROM pg_stat_database WHERE datname=current_database()",
    )
    return dict(
        java=cpu(java), pg=seen, rss=java.memory_info().rss, gc=float(info["GCT"]), io=list(map(int, io.split("|")))
    )


def monitor(run, times, stop):
    pg = run.postgres
    parent = psutil.Process(int((pg.data / "postmaster.pid").read_text().splitlines()[0]))
    java = psutil.Process(run.process.pid)
    while not stop.is_set():
        procs = [parent, *parent.children()]
        pss = 0
        for proc in procs:
            try:
                pss += proc.memory_full_info().pss
            except psutil.NoSuchProcess:
                pass
        times["pgPssBytes"].append(pss)
        times["jvmRssBytes"].append(java.memory_info().rss)
        times["poolAndOwner"].append(
            int(
                pg.sql(
                    "SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND usename='xa_mass_runtime'"
                )
            )
        )
        stop.wait(2)


def reports(api, run, agent, member, label, times, deadline, stop):
    login = member[0]
    while not stop.is_set() and time.monotonic() < deadline:
        begin = time.monotonic()
        if label == "member":
            api.http(run.url, API + "/usage/history?period=month", key=login)
            api.http(run.url, API + "/usage/statistics?period=month", key=login)
        if label == "customer":
            result = api.http(run.url, API + "/customers/history?period=month&user=c0001", key=agent)
            require(
                len(result["rows"]) == 50 and all(r["userId"] == "c0001" for r in result["rows"]),
                "Customer isolation",
            )
        if label == "customerMonth":
            detail = api.http(run.url, API + "/customers/statistics?period=month&user=c0001", key=agent)
            require(detail["customers"] == 1 and detail["totals"]["completed"] > 0, "Missing monthly total")
        if label == "agency":
            overview = api.http(run.url, API + "/customers/statistics?period=month", key=agent)
            rows = api.http(run.url, API + "/customers?period=month&snapshot=" + overview["snapshot"], key=agent)
            require(len(rows["rows"]) == 50, "Missing authorized roster")
        if label == "global":
            api.http(run.url, API + "/usage/statistics?scope=global&period=month&groupBy=agent")
        if label == "refusal":
            for tag, selection in [("refusal", "model=rare"), ("analysis", "user=c1001")]:
                path = API + "/usage/statistics?scope=global&view=analysis&period=30d&" + selection
                issued = time.monotonic()
                status, data, _ = api.gate.request(
                    "localhost", "GET", path, api.key, headers={"Content-Type": "application/json"}
                )
                elapsed = (time.monotonic() - issued) * 1000
                reply = json.loads(data)
                if status == 422 and reply.get("code") == "usage_query_timeout":
                    # Preserve this failure but still exercise the other cases and reconcile every call.
                    record("queryTimeout", metric=tag, ms=round(elapsed, 2))
                    times[tag + "Timeout"].append(elapsed)
                    continue
                if tag == "refusal":
                    require(status == 422 and reply.get("code") == "usage_analysis_too_large", "Wrong refusal")
                else:
                    require(status == 200 and reply["totals"]["completed"] > 0, "Missing single-user model analysis")
                times[tag].append(elapsed)
        if label == "trace":
            api.http(run.url, API + "/usage/history?scope=global&outcome=completed&limit=100")
        if label == "health":
            state = api.http(run.url, API + "/usage/storage")
            require(state["status"] == "ready" and not state["dropped"], "Storage degraded")
            times["backlog"].append(state["pending"])
            pending = state["rollup"].get("pendingSince")
            elapsed = int(time.time() * 1000) - pending if pending else 0
            times["rollupPendingMs"].append(max(0, elapsed))
            times["maxReadWait"].append(state["maxReadWaitMs"])
            times["maxPoolWait"].append(state["maxConnectionWaitMs"])
        if label != "refusal":
            times[label].append((time.monotonic() - begin) * 1000)
        stop.wait(max(0, 0.95 - (time.monotonic() - begin)))


def slow_download(gate, key, snapshot, stop, begun):
    # Throttle the actual TLS consumer as well as testing the blocked servlet boundary in Java.
    with closing(HTTPSConnection("localhost", gate.config.https_port, context=gate.context, timeout=8)) as client:
        client.connect()
        client.sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 4096)
        client.request(
            "GET",
            API + "/customers/export?period=month&snapshot=" + snapshot,
            headers={"Authorization": "Bearer " + key},
        )
        response = client.getresponse()
        require(response.status == 200, "Export error " + str(response.status))
        require(int(response.getheader("X-XA-Export-Rows")) >= 2000, "An export was truncated")
        require(response.read(3) == b"\xef\xbb\xbf", "Invalid CSV")
        begun.set()
        while not stop.wait(0.2) and response.read(2048):
            pass


def operators(api, run, times, round_id, loops, stop):
    def timed(label, route, data=None, **options):
        now = time.monotonic()
        result = api.http(run.url, route, data, **options)
        duration = 1000 * (time.monotonic() - now)
        times[label].append(duration)
        if duration > 100:
            record(
                "slowOperation", case=round_id, operation=label, endMs=int(time.time() * 1000), ms=round(duration, 2)
            )
        return result

    for i in range(loops):
        if stop.wait(0.3 if i == 0 else 3.8):
            return
        timed("directory", API + "/agents")
        timed("auth", "/api/v1/me")
        timed("disable", "/api/v1/users/agent20/enabled", {"enabled": False})
        key = timed("reissue", "/api/v1/users/agent20/access-key", {})["accessKey"]
        timed("reauth", "/api/v1/me", key=key)
        timed(
            "enroll",
            API + "/members",
            dict(userId=f"n{round_id}{i:02d}", displayName="Synthetic", agentId="agent20"),
            expected=201,
        )


def exercise(api, run, gate, sim, member, agent, label, index, count):
    pg = run.postgres
    configure_simulator(sim)
    start = int(sql(pg, "SELECT coalesce(max(seq),0) FROM llm.usage_calls"))
    times = defaultdict(list)
    stop = threading.Event()
    with ThreadPoolExecutor(max_workers=11) as jobs, closing(
        HTTPSConnection("localhost", gate.config.https_port, context=gate.context, timeout=30)
    ) as conn:
        conn.connect()
        wal = lsn(pg)
        begin = resources(run)
        begin_time = time.monotonic()
        futures = [jobs.submit(monitor, run, times, stop)]
        deadline = begin_time + count / 5 + 15
        tasks = {
            "C": ["member", "customer", "customerMonth", "agency", "global"],
            "D": ["member", "customer", "customerMonth", "agency", "global", "refusal", "health", "trace"],
            "R": ["trace", "customer", "health", "refusal"],
            "S": ["health", "customer", "customerMonth"],
        }.get(label, [])
        try:
            if label == "D":
                report = api.http(run.url, API + "/customers?period=month")
                begun = threading.Event()
                futures.append(jobs.submit(slow_download, gate, api.key, report["snapshot"], stop, begun))
                require(begun.wait(10), "Failed to start slow TLS download")
            futures.append(
                jobs.submit(operators, api, run, times, label.lower() + str(index), max(1, count // 20), stop)
            )
            for name in tasks:
                futures.append(jobs.submit(reports, api, run, agent, member, name, times, deadline, stop))
            launch = time.monotonic()
            for i in range(count):
                if i and i % 60 == 0:
                    for account in ("pro-a", "pro-b"):
                        sim.control("window", account=account, window="5h", remaining=100)
                time.sleep(max(0, launch + i / 5 - time.monotonic()))
                first, total = call(conn, member, i % 2 == 0)
                times["first"].append(first)
                times["total"].append(total)
            elapsed = time.monotonic() - launch
        finally:
            stop.set()
            for job in futures:
                job.result()
        end = resources(run)
    verify_turns(pg, sim, start, count)
    require(times["enroll"], "Management path did not run")
    values = {key: sample(v) for key, v in times.items()}
    record(
        "round",
        case=label,
        round=index,
        seconds=round(elapsed, 3),
        rate=round(count / elapsed, 3),
        javaSeconds=round(end["java"] - begin["java"], 3),
        gcSeconds=round(end["gc"] - begin["gc"], 3),
        io=dict(zip(("blocksRead", "hits", "tempBytes", "deadlocks"), (b - a for a, b in zip(begin["io"], end["io"])))),
        rss=end["rss"],
        wal=lsn(pg) - wal,
        pgSurvivorSeconds=round(sum(value - begin["pg"].get(pid, 0) for pid, value in end["pg"].items()), 3),
        metrics=values,
    )
    return times, count / elapsed


def compare(results):
    """Keep every sample, including the first. Compare identical loads, not different query shapes."""

    def stats(label, key):
        return sample([v for times, _ in results[label] for v in times[key]])

    failures = []
    base_rate = sum(rate for _, rate in results["A"]) / len(results["A"])
    for case in results:
        rate = sum(n for _, n in results[case]) / len(results[case])
        for measure in ("analysisTimeout", "refusalTimeout"):
            if any(times.get(measure) for times, _ in results[case]):
                failures.append(case + " " + measure)
        if rate < base_rate * 0.95:
            failures.append(case + " throughput")
        for measure in ("auth", "directory", "enroll", "disable", "reissue", "reauth"):
            record("management", case=case, metric=measure, **stats(case, measure))
        for measure in ("first", "total"):
            base = stats("A", measure)
            observed = stats(case, measure)
            record("comparison", case=case, metric=measure, rate=round(rate, 3), **observed)
            for quantile, floor, ratio in [("p95", 20, 0.05), ("p99", 50, 0.10)]:
                if observed[quantile] - base[quantile] > max(floor, ratio * base[quantile]):
                    failures.append(f"{case} {measure} {quantile}")
        if case in ("C", "D"):
            for measure, limit in [
                ("customer", 300),
                ("customerMonth", 500),
                ("member", 500),
                ("agency", 1000),
                ("global", 2000),
            ]:
                observed = stats(case, measure)
                record("report", case=case, metric=measure, **observed)
                if observed["p95"] >= limit:
                    failures.append(f"{case} {measure} p95")
    record("budgets", misses=failures)
    return failures


def plans(pg):
    high = int(sql(pg, "SELECT max(seq) FROM llm.usage_calls"))
    statements = {
        "customer": "SELECT * FROM llm.usage_calls WHERE user_id='c0001' AND finished>0 ORDER BY finished DESC,seq DESC LIMIT 51",
        "daily": "SELECT user_id,sum(completed),sum(consumption),sum(tokens) FROM llm.usage_user_day "
        "WHERE report_day>=CURRENT_DATE-30 GROUP BY user_id ORDER BY 3 DESC LIMIT 101",
        "analysis": "SELECT 1 FROM llm.usage_calls WHERE finished>=(extract(epoch from CURRENT_DATE-29)*1000)::bigint "
        f"AND finished<(extract(epoch from CURRENT_DATE+1)*1000)::bigint AND seq<={high} "
        "ORDER BY finished DESC,seq DESC LIMIT 1 OFFSET 50000",
        "customerBudget": "SELECT amount FROM llm.usage_calls WHERE user_id='c1001' "
        "AND finished>=(extract(epoch from CURRENT_DATE-29)*1000)::bigint AND finished<(extract(epoch from CURRENT_DATE+1)*1000)::bigint "
        f"AND seq<={high} ORDER BY finished DESC,seq DESC LIMIT 1 OFFSET 50000",
        "progress": "SELECT seq FROM llm.usage_calls WHERE seq>(SELECT applied FROM llm.usage_rollup_state) ORDER BY seq LIMIT 16384",
    }
    for title, statement in statements.items():
        plan = sql(pg, "EXPLAIN (ANALYZE, BUFFERS) " + statement)
        print("PLAN", title, plan, flush=True)
        if title == "daily":
            require("usage_calls" not in plan, "Daily report reads ledger")
        if title == "analysis":
            require("usage_time" in plan, "Analysis guard missed the time index")


def verify(args, root):
    rate = 1_000_000 if args.full_window else 2000
    rounds, count = (3, 240) if args.full_window else (1, 72)
    require(
        shutil.disk_usage(root).free > (220 if args.full_window else 5) * 2**30,
        "Check capacity of the temporary disk",
    )
    args.candidate = local_receipt(args.runtime_zip, root / "candidate.json")
    runtime = verified_runtime(args, root / "runtime")
    record(
        "inputs",
        baseline=digest(args.baseline_jar),
        host=digest(args.host_jar),
        candidate=runtime[2],
        full=args.full_window,
        repeatMixed=args.repeat_mixed,
        rate=rate,
        days=DAYS,
    )
    work = root / "work"
    work.mkdir()
    (work / "hosts").write_text("127.0.0.1 localhost\n")
    options = Namespace(
        gateway_fixture=Path("distribution/server").resolve(),
        redis_image=None,
        managed=True,
        remote_management=True,
        provider_affinity=True,
    )
    catalog = {"enabled": True, "candidate-count": 16, "member-creation-enabled": True}
    markers = {name: "sk-fake-" + name for name in ("pro-a", "pro-b", "max")}
    with ExitStack() as stack:
        sim = Simulator(stack, work)
        api, run, witness, gate, _ = stack.enter_context(
            standard_runtime(
                options,
                work,
                markers,
                {"redis": {}},
                runtime,
                catalog=catalog,
                usage_baseline=args.baseline_jar.resolve(),
            )
        )
        pg = run.postgres
        require(
            sql(pg, "SELECT max(version::int) FROM platform.flyway_schema_history WHERE type='SQL'") == "8",
            "Expected a V8 baseline",
        )
        origin = tls_origin(stack, sim, gate, work)
        # Pinned V8 data only. Start the study with the old read-only agent login
        # and keep that credential across the real upgrade, without adding retired
        # account-management routes to the current gateway.
        stop_process(run.process)
        agents = {i: "xak_" + secrets.token_urlsafe(32) for i in range(1, 21)}
        witness.add_credentials({"agent1": agents[1]})
        rows = ",".join(f"('agent{i}',{i},'Agent {i}','llm-agent','{hashlib.sha256(k.encode()).hexdigest()}')"
                        for i, k in agents.items())
        sql(pg, "INSERT INTO platform.users(user_id,ordinal,display_name,role_id,access_key_sha256) VALUES " + rows)
        require(sql(pg, "SELECT count(*) FROM llm.usage_calls") == "0", "Nonempty fixture")
        # A synthetic directory independent of live business data. Half belongs to agent1.
        sql(
            pg,
            """
            INSERT INTO platform.users(user_id,ordinal,display_name,role_id)
            SELECT 'c'||lpad(i::text,4,'0'),500+i,'Customer '||i,'llm-member'
              FROM generate_series(1,2000) i;
            INSERT INTO platform.user_projects(user_id,ordinal,project_id)
            SELECT user_id,0,'chat' FROM platform.users WHERE role_id='llm-member';
            INSERT INTO llm.customer_agents(customer_user_id,agent_user_id,created_at,created_by)
            SELECT 'c'||lpad(i::text,4,'0'),'agent'||(CASE WHEN i<=1000 THEN 1 ELSE 2+i%19 END),100,'root1'
              FROM generate_series(1,2000) i;
        """,
        )
        start = load_window(pg, rate, args.repeat_mixed)
        run.restart()
        children, _ = install(api, run, witness, gate, origin, work, args.host_jar.resolve(), stack, 12)
        member = issue(api, run, witness)

        def ready():
            return managers_ready(api, run, 12)

        def warm():
            run.wait_for(ready, 90, "two Java Hosts")
            configure_simulator(sim)
            boundary = int(sql(pg, "SELECT max(seq) FROM llm.usage_calls"))
            with closing(
                HTTPSConnection("localhost", gate.config.https_port, context=gate.context, timeout=30)
            ) as conn:
                for i in range(20):
                    call(conn, member, i % 2 == 0)
            verify_turns(pg, sim, boundary, 20)

        results = defaultdict(list)

        def phase(label, i):
            results[label].append(exercise(api, run, gate, sim, member, agents[1], label, i, count))

        warm()
        for i in range(rounds):
            phase("A", i)
        for _, child in children.values():
            stop_process(child)
        wal = lsn(pg)
        since = time.monotonic()
        run.restart(upgrade_usage=True)
        record("upgrade", seconds=round(time.monotonic() - since, 2))
        active_hosts = [launch() for launch, _ in children.values()]
        warm()

        def settled():
            state = api.http(run.url, API + "/usage/storage")
            return state["rollup"]["status"] == "ready" and not state["dropped"] and not state["pending"]

        if args.full_window:
            require(
                api.http(run.url, API + "/usage/storage")["rollup"]["status"] == "building",
                "Rebuild pressure test missed the historical scan",
            )
        for i in range(rounds):
            if not settled():
                phase("R", i)
        deadline = time.monotonic() + 7200
        while not settled():
            require(time.monotonic() < deadline, "Rebuild exceeded the study window")
            record("catchup", progress=sql(pg, "SELECT scan_seq,applied FROM llm.usage_rollup_state"))
            time.sleep(5)
        record("built", seconds=round(time.monotonic() - since, 2), wal=lsn(pg) - wal, **sizes(pg, REPORTS))
        for i in range(rounds):
            for label in ("B", "C", "D"):
                run.wait_for(settled, 30, "fresh projection before round")
                issued = time.monotonic()
                phase(label, i)
                run.wait_for(settled, 30, "projection after round")
                age = time.monotonic() - issued
                record("caughtUp", case=label, round=i, upperSeconds=round(age, 3))
                require(age <= 300, "Daily totals fell behind")
        failures = compare(results)
        if args.full_window:
            # Each A-D round is shorter than the coalescing timer. Check uninterrupted
            # traffic separately, without adding these different samples to the comparison.
            previous = api.http(run.url, API + "/usage/storage")["rollup"]["through"]
            times, _ = exercise(api, run, gate, sim, member, agents[1], "S", 0, 1250)
            applied = api.http(run.url, API + "/usage/storage")["rollup"]["through"]
            require(applied > previous, "No increment was published during sustained traffic")
            require(max(times["rollupPendingMs"]) < 300_000, "Projection exceeded five minutes")
            run.wait_for(settled, 30, "sustained traffic tail")
            record("sustained", appliedDuringTraffic=applied - previous)
        for dimension in ("model", "channel"):
            view = api.http(
                run.url, API + "/usage/statistics?scope=global&view=analysis&period=15m&groupBy=" + dimension
            )
            require(view["ranking"] and view["totals"]["completed"] > 0, "Empty recent platform analysis")
            record("interactive", dimension=dimension, completed=view["totals"]["completed"])
        # There are no hits. Searching across all 30 days must not scan the full ledger
        # or report success with a partial page, even if the analysis endpoint is protected.
        begin = time.monotonic()
        sparse = api.http(run.url, API + "/usage/history?scope=global&model=rare&period=30d", expected=422)
        require(sparse["code"] == "usage_history_too_sparse", "Sparse history did not hit the page budget")
        record("sparseHistory", ms=round(1000 * (time.monotonic() - begin), 2))
        run.wait_for(settled, 60, "last call")
        assert_counts = int(sql(pg, "SELECT count(*) FROM llm.usage_calls"))
        require(reconcile(pg) == assert_counts, "Reconciliation missed a call")
        plans(pg)
        require(start.date() == datetime.now(ZONE).date() - timedelta(days=DAYS - 1), "Study crossed a report day")
        for child in active_hosts:
            stop_process(child)
        stop_process(run.process)
        if args.repeat_mixed:
            require(not failures, "Mixed workload targets missed: " + ", ".join(failures))
            print("PASS repeated mixed workloads only (no expansion or recovery)", flush=True)
            return
        sql(
            pg,
            """
            INSERT INTO platform.users(user_id,ordinal,display_name,role_id)
            SELECT 'c'||i,(SELECT max(ordinal) FROM platform.users)+i-2000,'New customer '||i,'member'
              FROM generate_series(2001,4000) i;
            INSERT INTO platform.user_projects(user_id,ordinal,project_id)
            SELECT 'c'||i,0,'chat' FROM generate_series(2001,4000) i;
            INSERT INTO llm.customers SELECT 'c'||i FROM generate_series(2001,4000) i;
            INSERT INTO llm.customer_agents(customer_user_id,agent_user_id,created_at,created_by)
            SELECT 'c'||i,'agent1',100,'root1' FROM generate_series(2001,4000) i;
        """,
        )
        seed(pg, rate * 3, extra=True)
        # These inserts deliberately bypass the test application. A restart must rescan the committed tail.
        restarting = time.monotonic()
        run.restart()
        serving = time.monotonic()
        run.wait_for(settled, 1200, "triple-volume tail")
        record(
            "tail",
            readySeconds=round(serving - restarting, 3),
            projectedSeconds=round(time.monotonic() - restarting, 3),
        )
        require(reconcile(pg) == assert_counts + rate * 3, "Expansion mismatched")
        record("expanded", **sizes(pg, REPORTS))
        start = time.monotonic()
        roster = api.http(run.url, API + "/customers?period=month", key=agents[1])
        require(roster["total"] == 3001, "Expanded roster omitted customers")
        record("roster", users=roster["total"], seconds=round(time.monotonic() - start, 3))
        backup(pg, runtime[0], work)
        if args.full_window:
            require(not failures, "Mixed workload targets missed: " + ", ".join(failures))
        print("PASS controlled consumption study", flush=True)


if __name__ == "__main__":
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("--runtime-zip", required=True, type=Path)
    parser.add_argument("--host-jar", required=True, type=Path)
    parser.add_argument("--baseline-jar", required=True, type=Path)
    parser.add_argument("--full-window", action="store_true")
    parser.add_argument(
        "--repeat-mixed",
        action="store_true",
        help="Repeat the full-sized comparison and reconciliation without the separate expansion and backup",
    )
    args = parser.parse_args()
    require(not args.repeat_mixed or args.full_window, "Repeating the comparison needs the full data window")
    os.umask(0o077)
    require(set(psutil.net_if_addrs()) == {"lo"}, "Run under unshare -n with loopback only")
    with tempfile.TemporaryDirectory(dir="/tmp", prefix="xa-usage-study-") as directory:
        verify(args, Path(directory))
