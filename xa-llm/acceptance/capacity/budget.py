"""Per-run Linux limits for the mixed Nightly. Never change a parent cgroup."""

from contextlib import contextmanager, ExitStack
import os
from pathlib import Path
import secrets
import subprocess
import sys

ROOT = Path("/sys/fs/cgroup")


def layout(allowed, scale):
    cores = scale["runtimeCpus"]
    shared = scale["shared"]
    if len(allowed) < 4 or cores not in (2, 3) or not isinstance(shared, bool) or (not shared and cores != 2):
        raise ValueError("Unsupported delivery CPU layout")
    runtime = allowed if shared else allowed[:cores]
    helpers = allowed if shared else allowed[cores:]
    return runtime, helpers, {"runtime": (cores, 4096), "host": (2, 2048), "nginx": (1, 512)}


def write(file, value):
    subprocess.run(
        ["sudo", "-n", "tee", str(file)],
        input=str(value) + "\n",
        text=True,
        stdout=subprocess.DEVNULL,
        check=True,
        timeout=10,
    )


def fields(path):
    return {k: int(v) for k, v in (line.split() for line in path.read_text().splitlines())}


def metrics(path):
    cpu = fields(path / "cpu.stat")
    return dict(
        peakBytes=int((path / "memory.peak").read_text()),
        swapBytes=int((path / "memory.swap.current").read_text()),
        oom=fields(path / "memory.events")["oom_kill"],
        throttledMicros=cpu["throttled_usec"],
    )


class Budget:
    def __init__(self, stack, record, scale):
        self.record = record
        allowed = sorted(os.sched_getaffinity(0))
        if len(allowed) < 4 or not (ROOT / "cgroup.controllers").is_file():
            raise RuntimeError("Mixed Nightly requires four available Linux CPUs and cgroup v2")
        # A parent's quota also applies to a child with a more generous limit.
        quota, period = (
            (ROOT / "cpu.max").read_text().split() if (ROOT / "cpu.max").exists() else ("max", "0")
        )
        memory = (ROOT / "memory.max").read_text().strip() if (ROOT / "memory.max").exists() else "max"
        if (quota != "max" and int(quota) < 4 * int(period)) or (memory != "max" and int(memory) < (8 << 30)):
            raise RuntimeError("Runner quota cannot accommodate the isolated experiment")
        self.runtime, self.helpers, self.limits = layout(allowed, scale)
        self.redis_options = [
            "--cpuset-cpus",
            ",".join(map(str, self.helpers)),
            "--cpus",
            "1",
            "--memory",
            "1g",
            "--memory-swap",
            "1g",
        ]
        self.groups = {}
        for role, (cpus, mib) in self.limits.items():
            group = ROOT / ("xa-nightly-" + role + "-" + secrets.token_hex(8))
            subprocess.run(["sudo", "-n", "mkdir", str(group)], check=True, timeout=10)
            stack.callback(subprocess.run, ["sudo", "-n", "rmdir", str(group)], check=True, timeout=10)
            self.groups[role] = group
            write(group / "cpu.max", f"{cpus * 100000} 100000")
            write(group / "memory.max", mib << 20)
            write(group / "memory.swap.max", 0)
        # Child services inherit this mask. The launcher also pins the already-running load JVM.
        os.sched_setaffinity(0, self.helpers)
        stack.callback(os.sched_setaffinity, 0, allowed)
        record.update(allowedCPUs=allowed, runtimeCPUs=self.runtime, helperCPUs=self.helpers,
                      limits=self.limits, redisMiB=1024)

    def runtime_command(self, command):
        return [
            sys.executable,
            "-I",
            str(Path(__file__).resolve()),
            str(self.groups["runtime"]),
            ",".join(map(str, self.runtime)),
            *command,
        ]

    def verify_helpers(self, load, origin, postgres):
        for pid in (load, origin, postgres):
            if sorted(os.sched_getaffinity(pid)) != self.helpers:
                raise RuntimeError("Helper CPU affinity mismatch")

    def verify_redis(self, container):
        pid = int(
            subprocess.check_output(
                ["docker", "inspect", "--format", "{{.State.Pid}}", container], timeout=10
            )
        )
        relative = Path(f"/proc/{pid}/cgroup").read_text().strip().removeprefix("0::/")
        group = (ROOT / relative).resolve()
        if (
            ROOT not in group.parents
            or sorted(os.sched_getaffinity(pid)) != self.helpers
            or (group / "cpu.max").read_text().split() != ["100000", "100000"]
            or int((group / "memory.max").read_text()) != 1 << 30
            or int((group / "memory.swap.max").read_text()) != 0
        ):
            raise RuntimeError("Redis cgroup mismatch")
        self.redis_group = group

    def verify(self, role, pid):
        group = self.groups[role]
        if role != "runtime":
            write(group / "cgroup.procs", pid)
        cpus, mib = self.limits[role]
        expected = self.runtime if role == "runtime" else self.helpers
        if (
            str(pid) not in (group / "cgroup.procs").read_text().split()
            or sorted(os.sched_getaffinity(pid)) != expected
            or (group / "cpu.max").read_text().split() != [str(cpus * 100000), "100000"]
            or int((group / "memory.max").read_text()) != mib << 20
            or int((group / "memory.swap.max").read_text()) != 0
        ):
            raise RuntimeError(f"Runtime budget mismatch for {role}")

    def snapshot(self):
        snapshot = {name: metrics(path) for name, path in self.groups.items()}
        if hasattr(self, "redis_group") and self.redis_group.exists():
            self.record["redis"] = metrics(self.redis_group)
        if "redis" in self.record:
            snapshot["redis"] = self.record["redis"]
        return snapshot


@contextmanager
def isolated(record, scale):
    with ExitStack() as stack:
        budget = Budget(stack, record, scale)
        try:
            yield budget
        finally:
            record["final"] = budget.snapshot()


if __name__ == "__main__":
    # Join before exec so startup, native memory and all JVM threads share the same limit.
    group = Path(sys.argv[1])
    if group.parent != ROOT or not group.name.startswith("xa-nightly-runtime-"):
        raise ValueError("Unexpected group")
    write(group / "cgroup.procs", os.getpid())
    os.sched_setaffinity(0, set(map(int, sys.argv[2].split(","))))
    os.execvp(sys.argv[3], sys.argv[3:])
