"""Single-session public Pi workload. No worktree files, credentials or test oracle in the CLI."""
from hashlib import sha256
import json
from pathlib import Path
import subprocess
import tarfile
import tempfile

import coding_project as task
from coding_host import check

REVISION = "83b3438d3008f518c2538c871025fd7aaa9369f3"
ARCHIVE = "1762a6758b1c47d719d7f3859183b40b675a175c88d3620c993fd41d08a1f4b4"
NODE = "node@sha256:da569d43a16b0fb87cfd57abdbf55e8bf7175a19683ebca4328bbddb68061a4c"
PACKAGE = "packages/coding-agent/"
TARGET = PACKAGE + "src/core/cache-stats.ts"
TEST = PACKAGE + "test/cache-stats.test.ts"

ORACLE = """
import { expect, test } from "vitest"
import * as old from "./before.ts"
import * as now from "./packages/coding-agent/src/core/cache-stats.ts"
const prices = {getModel: () => ({cost:{cacheRead:1}})}
const msg = (model, input, cacheRead=0, cacheWrite=0, timestamp=100) => ({
    type:"message", message:{role:"assistant", model, provider:"test", timestamp,
    usage:{input, cacheRead, cacheWrite, cost:{input:input*.001,cacheRead:cacheRead*.0001,cacheWrite:cacheWrite*.001}}}
})
const warm = msg("one",0,0,5000)
const miss = msg("past",5000)
const hit = msg("new", 400,5000,0,200)
const entries = [warm,miss]
test("prior prices", () => {
    let calls = 0
    const guarded = {getModel: () => {calls++; throw new Error("historical price")}}
    expect(() => old.detectCacheMiss(entries,hit.message,guarded)).toThrow("historical price")
    expect(calls).toBe(1)
    expect(now.detectCacheMiss(entries,hit.message,guarded)).toBeUndefined()
    expect(calls).toBe(1)
})
test("unchanged semantics", () => {
    const warmEvent = {type:"usage",kind:"cache_warm",timestamp:"2024-01-01T00:00:00Z",
        provider:"test",model:"one",usage:warm.message.usage}
    const switched = msg("alias",5000)
    switched.message.responseModel="one"
    for (const middle of [[],[warmEvent],[{type:"branch_summary"}],[{type:"compaction"}],
                          [miss],[miss,msg("past",0)],[switched],[hit,miss,miss]]) {
        for (const prior of [[],[warm],[miss],[warm,miss]]) {
            const history=prior.concat(middle)
            expect(now.computeCacheWaste(history, prices)).toEqual(old.computeCacheWaste(history, prices))
            const current=now.collectCacheMisses(history,prices), reference=old.collectCacheMisses(history,prices)
            expect(current).toEqual(reference)
            for(const key of reference.keys()) expect(current.has(key)).toBe(true)
            for(const {message} of [hit,miss,switched,msg("new",1023),msg("one",1024),msg("old",0)])
                expect(now.detectCacheMiss(history,message,prices)).toEqual(old.detectCacheMiss(history,message,prices))
        }
    }
})
"""


def prepare(archive, modules, path, proof):
    check(sha256(archive.read_bytes()).hexdigest() == ARCHIVE, "Unverified Pi snapshot")
    records = {}
    with tarfile.open(archive) as bundle:
        check(bundle.pax_headers.get("comment") == REVISION, "Pi commit mismatch")
        lock = json.load(bundle.extractfile("package-lock.json"))
        for entry in bundle:
            if entry.isfile() and entry.name.startswith(PACKAGE) and entry.name.endswith(".ts"):
                records[entry.name] = bundle.extractfile(entry).read()
    version = json.loads((modules / "vitest/package.json").read_bytes())["version"]
    check(lock["packages"]["node_modules/vitest"]["version"] == version, "Unexpected Vitest version")
    path.mkdir()
    for name, body in records.items():
        file = path / name
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_bytes(body)
    for item in [path, *path.rglob("*")]:
        item.chmod(0o755 if item.is_dir() else 0o444)
    (path / TARGET).chmod(0o666)
    before = tests(path, records, modules)
    proof.update(piCommit=REVISION, before=before, vitest=version)
    check(before == dict(public=True, semantics=True, noHistoricalPrices=False), "Unproven Pi baseline")
    return records


def tests(path, records, modules):
    check(all(not f.is_symlink() for f in path.rglob("*")), "Unexpected symlink")
    names = {f.relative_to(path).as_posix() for f in path.rglob("*") if f.is_file()}
    check(names == records.keys() and all((path / k).read_bytes() == v for k, v in records.items() if k != TARGET),
          "Unexpected Pi changes")
    check((path / TARGET).stat().st_size <= 65536, "Unbounded edit")
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        for name, body in {TEST: records[TEST], TARGET: (path / TARGET).read_bytes(),
                           "before.ts": records[TARGET], "check.test.ts": ORACLE.encode()}.items():
            file = root / name
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_bytes(body)
        (root / "node_modules").mkdir()
        for item in [root, *root.rglob("*")]:
            item.chmod(0o755 if item.is_dir() else 0o444)
        with task.container("-v", f"{root}:/task:ro", "-v", f"{modules}:/task/node_modules:ro",
                            NODE, "sleep", "90") as name:
            proc = subprocess.run(["docker", "exec", name, "node", "node_modules/vitest/vitest.mjs", "run",
                                   "--no-cache", "--maxWorkers=1", "--reporter=json", TEST, "check.test.ts"],
                                  timeout=50, capture_output=True)
            check(proc.returncode in (0, 1) and proc.stdout.startswith(b"{"), "Pi runner failed")
            results = json.loads(proc.stdout)["testResults"]
            public, = [r for r in results if r["name"].endswith(TEST)]
            hidden, = [r for r in results if r["name"].endswith("/check.test.ts")]
            cases = {r["title"]: r["status"] == "passed" for r in hidden["assertionResults"]}
            return dict(public=public["status"] == "passed" and bool(public["assertionResults"]),
                        semantics=cases["unchanged semantics"], noHistoricalPrices=cases["prior prices"])

def code(args, path, records, bridge, consumer, marker, budget, proof):
    with task.coding_session(args.claude, path, bridge, consumer, budget, proof, target=TARGET, search=True) as ask:
        first = ask(f"Task {marker}. In the public Pi snapshot use Read on {TARGET} and inspect SessionEntry "
                    "and a caller in interactive-mode.ts using Grep. Explain the cache stats data path with "
                    "code references in under 150 words. Read-only. Keep tool uses focused.")
        check(("Read", "cache-stats.ts") in first, "Expected Pi source read")
        ask("Follow up on that source. Explain how warming, switching models and compaction affect "
            "detectCacheMiss and the cost of scanning history. Briefly cite the code. No edits yet.")
        check((path / TARGET).read_bytes() == records[TARGET], "Unexpected change during analysis")
        prompt = (f"Use Edit on {TARGET} only. Optimize detectCacheMiss for one new message so it computes only "
                  "previous state and the current miss. Never look up unrelated historical prices or build "
                  "history totals/maps for this path. A state-only forward scan is fine. Share state transition "
                  "logic if possible. Keep all exported APIs, sticky cache activity, warm/reset/branch semantics, "
                  "zero-token behavior, pricing and noise rules. Tests run separately. Summarize briefly.")
        for _ in range(2):
            result = ask(prompt)
            check(("Edit", "cache-stats.ts") in result and (path / TARGET).read_bytes() != records[TARGET],
                  "Missing Pi edit")
            verdict = tests(path, records, args.pi_node_modules)
            proof["attempts"][-1]["tests"] = verdict
            if all(verdict.values()):
                proof.update(repaired=True)
                return
            prompt = (f"Independent checks (true means pass): {json.dumps(verdict)}. "
                      f"Correct {TARGET} once with Edit. Preserve the API and avoid historical price lookups.")
        check(False, "Pi checks still failing")
