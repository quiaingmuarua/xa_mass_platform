"""Reuse the Linux process/machine probes and CPU calibration of Worker Call Performance."""

from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import platform
import resource
import subprocess
import sys
import threading
import time

import anthropic

from coding_host import check

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "integrations/worker-call-performance"))
import run_worker_call_performance as perf


def machine():
    return dict(perf.machine_sample(), swap=perf.swap_counters())


def environment():
    def output(*args):
        return subprocess.check_output(args, text=True).strip().splitlines()[0]

    cpu = next((
        line.split(":")[1].strip()
        for line in Path("/proc/cpuinfo").read_text().splitlines()
        if line.startswith("model name")
    ), platform.machine())
    return dict(
        cpu=cpu,
        limits={k: (Path("/sys/fs/cgroup") / k).read_text().strip()
                for k in ("cpu.max", "memory.max", "pids.max") if (Path("/sys/fs/cgroup") / k).is_file()},
        affinity=sorted(os.sched_getaffinity(0)),
        kernel=platform.release(),
        memoryBytes=os.sysconf("SC_PHYS_PAGES") * os.sysconf("SC_PAGE_SIZE"),
        nofile=resource.getrlimit(resource.RLIMIT_NOFILE),
        nproc=resource.getrlimit(resource.RLIMIT_NPROC),
        java=output("java", "--version"),
        python=platform.python_version(),
        anthropic=anthropic.__version__,
        docker=output("docker", "version", "--format", "{{.Server.Version}}"),
        image=output("docker", "image", "inspect", perf.REDIS_IMAGE, "--format", "{{.Id}}"),
        commit=output("git", "-C", str(ROOT), "rev-parse", "HEAD"),
        idle=machine(),
    )


def calibrate(client, path):
    jars = list((perf.MODULE / "build/install/xa-mass-worker-call-performance/lib").glob("*call-performance*.jar"))
    check(len(jars) == 1, "Install Worker Call Performance calibration harness first")
    return dict(
        perf.calibrate_host(client, path), calibrationJarSha256=hashlib.sha256(jars[0].read_bytes()).hexdigest()
    )


@contextmanager
def heap(pid, role, data):
    proc = subprocess.Popen(
        ["jstat", "-gc", str(pid), "1000"], text=True, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL
    )

    def pump():
        columns = proc.stdout.readline().split()
        for line in proc.stdout:
            raw = dict(zip(columns, line.split()))
            try:
                data[role] = dict(
                    heapKiB=sum(float(raw[k]) for k in ("S0U", "S1U", "EU", "OU")),
                    gcCount=int(raw["YGC"]) + int(raw["FGC"]),
                    gcSeconds=float(raw["GCT"]),
                )
            except (KeyError, ValueError):
                continue

    th = threading.Thread(target=pump, daemon=True)
    th.start()
    try:
        yield
    finally:
        proc.terminate()
        proc.wait(timeout=8)
        th.join(3)
        proc.stdout.close()


class Monitor:
    def __init__(self, output, redis, pids):
        self.output, self.redis, self.pids = output, redis, pids
        self.jvm = {}
        self.samples = []
        self.failure = None
        self.stop = threading.Event()

    def take(self):
        info = self.redis.info()
        sample = dict(
            t=time.monotonic(),
            machine=machine(),
            redis=dict(
                cpuSeconds=info["used_cpu_user"] + info["used_cpu_sys"],
                rssBytes=info["used_memory_rss"],
                usedMemory=info["used_memory"],
                clients=info["connected_clients"],
                commands=info["total_commands_processed"],
            ),
        )
        for role, pid in self.pids.items():
            entry = perf.process_sample(pid)
            sample[role] = dict(entry, **self.jvm.get(role, {}))
            check(entry["nativeThreads"] < 1024 and entry["openFileDescriptors"] < 8192, "Resource guard")
        return sample

    def record(self):
        try:
            with self.output.open("a") as out:
                while not self.stop.is_set():
                    sample = self.take()
                    out.write(json.dumps(sample) + "\n")
                    self.samples.append(sample)
                    self.stop.wait(max(0, sample["t"] + 1 - time.monotonic()))
        except Exception as exc:
            self.failure = exc

    def validate(self):
        if self.failure:
            raise self.failure

    def __enter__(self):
        self.thread = threading.Thread(target=self.record, daemon=True)
        self.thread.start()
        return self

    def __exit__(self, *args):
        self.stop.set()
        self.thread.join(8)
        check(not self.thread.is_alive(), "Sampler did not exit")
        self.validate()


def resources(samples, start, end):
    rows = [r for r in samples if start <= r["t"] < end]
    if len(rows) < 2:
        return {}
    lo, hi = rows[0], rows[-1]
    span = hi["t"] - lo["t"]
    roles = {}
    for role in set(lo) - {"t", "machine"}:
        a, b = lo[role], hi[role]
        avg = (b["cpuSeconds"] - a["cpuSeconds"]) / span
        record = dict(
            cpuCores=round(avg, 5),
            peakRssMiB=round(max(s[role]["rssBytes"] for s in rows) / 2**20, 2),
            endRssMiB=round(b["rssBytes"] / 2**20, 2),
        )
        for k in ("openFileDescriptors", "nativeThreads", "heapKiB", "clients", "usedMemory"):
            if k in a:
                record[k] = max(s[role][k] for s in rows)
        for k in ("gcCount", "gcSeconds", "commands"):
            if k in a:
                record[k] = round(b[k] - a[k], 4)
        roles[role] = record
    delta = {k: v - lo["machine"]["cpuJiffies"][k] for k, v in hi["machine"]["cpuJiffies"].items()}
    network = {
        k: {metric: val - lo["machine"]["network"][k][metric] for metric, val in v.items()}
        for k, v in hi["machine"]["network"].items()
        if isinstance(v, dict) and k in lo["machine"]["network"]
    }
    return dict(
        seconds=round(span, 4),
        samples=len(rows),
        roles=roles,
        network=network,
        maxGap=max(b["t"] - a["t"] for a, b in zip(rows, rows[1:])),
        machineBusy=round(1 - delta["idle"] / max(1, sum(delta.values())), 4),
        swapChanged=lo["machine"]["swap"] != hi["machine"]["swap"],
        redisOps=round(roles["redis"]["commands"] / span, 3),
    )
