"""The same verified model roster for task delivery and short-stream throughput."""

import json
import time
from pathlib import Path

from coding_host import check
from run_provider_proof import create_user
from . import provider, stream_load
from .world import child

MODEL = "model-a"
REMOTE = "remote"
LOCAL = ("local-01", "local-02")
PROCESSES = 4
IN_FLIGHT = 256


def topology(smoke):
    unit = 1 if smoke else 100
    return {name: (unit * (2 if name == REMOTE else 1), [MODEL]) for name in (*LOCAL, REMOTE)}


def configure(w, args, directory, tokens):
    args.provider_affinity = True
    w.runtime_flags[0] = "-XX:ActiveProcessorCount=2"
    providers = {}
    for name in LOCAL:
        seats, models = w.topology[name]
        pid, pipe, url = w.stack.enter_context(child(provider.start, models, tokens[name], delivery=True))
        w.providers[name] = pipe, url, tokens[name]
        w.pids["origin-" + name] = pid
        key = directory / (name + ".key")
        key.write_text(tokens[name])
        key.chmod(0o600)
        providers[name] = dict(
            endpoint=url + "/v1/messages",
            authentication="bearer",
            apiKeyFile=key.name,
            models=models,
            maxParallel=seats,
        )
    config = directory / "builtin.json"
    config.write_text(json.dumps(dict(hostKey="runtime-main", providers=providers)))
    args.built_in = lambda gate: config


def qualified(w):
    count = sum(n for n, _ in w.topology.values())
    roster = w.run.workers("chat-workers", count)
    if len(roster) != count:
        return False
    seen, slots, network = {}, set(), []
    for row in roster:
        props = row.get("workerProperties")
        if not props or "llm.providerId" not in props:
            return False
        name, ordinal = props["llm.providerId"], int(props["llm.replica"])
        wid = row["workerId"]
        local = name in LOCAL
        if not local:
            network.append(wid)
        size, models = w.topology[name]
        check(
            1 <= ordinal <= size
            and (name, ordinal) not in slots
            and wid not in seen
            and props["llm.hostKey"] == ("runtime-main" if local else "capacity-" + name)
            and (row["endpointManagerId"] == "system-builtin") == local
            and json.loads(props["chat.models"]) == models,
            "Mixed Worker identity mismatch",
        )
        slots.add((name, ordinal))
        seen[wid] = (name, ordinal, models)
    check(all(seen.get(k) == value for k, value in w.workers.items()), "Worker roster changed")
    if not w.run.network_connected(network):
        return False
    w.workers.update(seen)
    return True


def verify_return(w, phase):
    def returned():
        states = w.run.observe("/worker-groups/chat-workers/workers:scheduling-observe", list(w.workers))
        total = sum(states.get(i) == "hot-score-overdue" for i in w.workers)
        w.identity[phase] = total
        return total == len(w.workers)

    w.run.wait_for(returned, 70, "Worker eligibility " + phase)


def start_clients(w, api, gateway):
    keys = [w.run.consumer_key, create_user(api, w.run, w.witness, "peer1", projects=["chat"])]
    w.keys = keys
    w.clients = w.pool(
        gateway.admin_url + "/api/v1/llm",
        keys,
        str(gateway.ca_file),
        stream_load.start,
        "load",
        PROCESSES,
        IN_FLIGHT,
    )


def batch(w, kind, rate, seconds, *, guard=0, direct=False, recovery=0, speed=1, interrupt=False):
    # Only change the rate between phases. The overload and recovery share an open loop.
    start = time.monotonic() + 1
    job = dict(
        kind=kind,
        speed=speed,
        rate=rate,
        start=start,
        seconds=seconds,
        guard=guard,
        recovery=recovery,
        end=start + seconds + 2 * guard + recovery,
        nonce=w.marker + "-" + str(time.monotonic_ns()),
        processes=PROCESSES,
        inFlight=IN_FLIGHT,
        model=MODEL,
    )
    if interrupt:
        check(speed == 10 and kind == "multi" and not direct and guard > 0, "Smoke interruption only")
        job["interruptAt"] = start + guard
    if direct:
        job["direct"] = {MODEL: [(url, key) for _, url, key in w.providers.values()]}
    return job, w.collect(w.clients, job, start + guard)


def verify_final_log(w):
    """Check even the lines appended during drain and shutdown."""
    from .report import RECEIPT

    private = [w.marker, *w.keys, w.supply, *(k for _, _, k in w.providers.values())]
    observed = 0
    with w.log.open(errors="replace") as reader:
        for line in reader:
            check(not any(k in line for k in private), "Private marker in Runtime log")
            observed += len(RECEIPT.findall(line))
    check(observed == w.receipts, "Late or unaccounted Runtime receipt")
    w.identity["verifiedReceipts"] = observed


def verify_launch(pid, spec):
    """Read only the experiment flags. Never retain the full JVM command line."""
    args = Path(f"/proc/{pid}/cmdline").read_bytes().split(b"\0")
    for prefix, value in (
        ("-XX:ActiveProcessorCount=", spec["resourceLimits"]["runtime"][0]),
        ("-Xmx", "2g"),
        ("--xa.mass.kernel-pacer.assignment-batch-limit=", spec["assignmentBatch"]),
        ("--xa.mass.scenarios.llm.max-active-sessions=", spec["sessions"]),
        ("--xa.mass.scenarios.llm.candidate-count=", spec["candidates"]),
        ("--spring.threads.virtual.enabled=", str(spec["virtualThreads"]).lower()),
    ):
        found = [arg for arg in args if arg.startswith(prefix.encode())]
        check(found == [(prefix + str(value)).encode()], "Unexpected Runtime option " + prefix)
