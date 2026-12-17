"""Independent HTTP caller for the six named short-stream Runtime Boundary cases."""
import hashlib
import http.client
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import sys
import tempfile
import time
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen
import uuid

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[4]
sys.path.insert(0, str(REPO / ".github/scripts"))
from cleanup_redis_test_scope import cleanup
import redis

GROUP = "short-sse-workers"
PROJECT = "short-sse"
ENDPOINT = "/api/v1/internal/short-sse"
JAVA = os.environ["SHORT_SSE_JAVA"]
REDIS = os.environ.get("XA_MASS_REDIS_URL", "redis://127.0.0.1:6379/15")


def require(condition, message):
    if not condition:
        raise AssertionError(message)


def eventually(fn, message, seconds=10):
    until = time.monotonic() + seconds
    while True:
        result = fn()
        if result:
            return result
        if time.monotonic() >= until:
            raise AssertionError(message)
        time.sleep(0.025)


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


class Stream:
    def __init__(self, world, source, block=False):
        self.id = str(uuid.uuid4())
        self.source = source
        self.world = world
        self.opened = time.monotonic()
        if block:
            (world.root / (self.id + ".block")).touch()
        # Disconnect the actual servlet peer for the writer loss case.
        port = world.port if source == "writerlost" else world.proxy
        self.conn = http.client.HTTPConnection("127.0.0.1", port, timeout=15)
        world.connections.append(self.conn)
        self.conn.request("POST", ENDPOINT + "/" + self.id,
                          json.dumps({"taskId": world.task, "source": source}),
                          {"Authorization": "Bearer " + world.owner, "Content-Type": "application/json"})
        self.response = self.conn.getresponse()
        require(self.response.status == 200 and "text/event-stream" in self.response.getheader("Content-Type", ""),
                f"Stream admission failed with HTTP {self.response.status}")
        self.message_id = self.response.getheader("X-XA-Message-Id")
        self.values = []

    def event(self):
        name = None
        fields = []
        while True:
            raw = self.response.readline(128 * 1024)
            if not raw:
                return "eof", {}
            line = raw.rstrip(b"\r\n").decode("utf8")
            if not line:
                if name is not None:
                    return name, json.loads("\n".join(fields))
                continue
            if line.startswith("event:"):
                name = line[6:].strip()
            elif line.startswith("data:"):
                fields.append(line[5:].lstrip(" "))

    def first(self):
        name, item = self.event()
        require(name == "data" and item == {"seq": 1, "data": "first-" + self.source + "\n标签"},
                f"Missing first complete upstream event ({name}, {item.get('reason', '')})")
        self.values.append(item["data"])
        self.world.record.setdefault("firstEventMillis", {})[self.source] = round((time.monotonic()-self.opened)*1000)
        require(not (self.world.root / (self.source + ".closed")).exists(), "Upstream had already closed")
        return self

    def requests(self):
        path = self.world.root / (self.source + ".requests")
        return path.read_text().splitlines() if path.exists() else []

    def fault(self, kind):
        ids = self.requests()
        require(len(ids) == 1, "Expected one actual upstream request")
        (self.world.root / (ids[0] + ".fault")).write_text(kind)

    def release(self):
        (self.world.root / (self.source + ".release")).touch()

    def end(self, success=True):
        while True:
            name, value = self.event()
            if name != "data":
                break
            require(value["seq"] == len(self.values) + 1, "Skipped sequence at HTTP consumer")
            self.values.append(value["data"])
        if success:
            require(name == "complete", f"Expected complete; got {name} {value.get('reason', '')}")
            require(self.values == ["first-" + self.source + "\n标签", "尾-" + self.source, "end-" + self.source],
                    "A stream received another call's data or the wrong SSE framing")
            body = "".join(self.values).encode()
            require(value["sha256"] == hashlib.sha256(body).hexdigest() and value["bytes"] == len(body)
                    and value["lastSeq"] == 3 and value["workerId"] in self.world.worker_ids,
                    "Completion receipt did not match delivered bytes and Worker")
            require(self.event()[0] == "eof", "Unexpected event after completion")
        else:
            require(name in ("eof", "error"), f"Incomplete stream reported {name}")
        self.world.record.setdefault("streamEnds", {})[self.source] = value.get("reason", name)
        return value

    def require_closed(self):
        eventually(lambda: (self.world.root / (self.source + ".closed")).exists(), "Upstream did not close")
        require(not (self.world.root / (self.source + ".finished")).exists(), "Expected upstream abort")


class World:
    def __init__(self, case):
        self.case = case
        parent = Path("build/short-sse") / case
        parent.mkdir(parents=True, exist_ok=True)
        self.root = Path(tempfile.mkdtemp(dir=parent)).resolve()
        self.scope = "test_short_sse_" + uuid.uuid4().hex
        self.record = {"case": case, "stage": "bootstrap", "scope": self.scope}
        self.processes = []
        self.connections = []
        self.worker_ids = set()
        self.admin, self.owner, self.other = ("xak_" + secrets.token_urlsafe(32) for _ in range(3))
        self.port, self.ws = free_port(), free_port()
        while self.ws == self.port:
            self.ws = free_port()

    def launch(self, args, name):
        with (self.root / (name + ".log")).open("ab") as log:
            process = subprocess.Popen(args, stdout=log, stderr=subprocess.STDOUT)
        self.processes.append(process)
        return process

    def api(self, method, path, body=None, key=None):
        headers = {"Content-Type": "application/json", "Authorization": "Bearer " + (key or self.admin)}
        req = Request(f"http://127.0.0.1:{self.port}" + path, method=method,
                      data=json.dumps(body).encode() if body is not None else None, headers=headers)
        with urlopen(req, timeout=5) as response:
            data = response.read()
            return json.loads(data) if data else None

    def start(self):
        peer = self.launch([sys.executable, str(HERE / "peer.py"), str(self.root), str(self.port)], "peer")
        ports = self.root / "ports"
        eventually(lambda: self.alive(peer) and ports.exists(), "No unbuffered proxy/upstream")
        self.origin, self.proxy = map(int, ports.read_text().split())
        # Reuse the Runtime's built-in role definitions with fresh test-only credentials.
        seed = json.loads((REPO / "server_jvm/src/main/resources/users/development-directory.json").read_text(encoding="utf-8"))
        for user, key in zip(seed["users"], [self.admin, self.owner, self.other], strict=True):
            user["accessKeySha256"] = hashlib.sha256(key.encode()).hexdigest()
            user["projectIds"] = [PROJECT] if user["userId"] == "1001" else []
        seed_path = self.root / "users.json"
        seed_path.write_text(json.dumps(seed))
        self.runtime = self.launch([JAVA, "-Xmx384m", "-XX:ActiveProcessorCount=4",
                "-Dshort.sse.proof.control=" + str(self.root), "-cp", os.environ["SHORT_SSE_SERVER_CP"],
                "com.xa.mass.server.task.call.ProofRuntime", "--spring.config.additional-location=classpath:/short-sse.yaml",
                f"--server.port={self.port}", f"--proof.ws={self.ws}", "--xa.mass.redis.scope=" + self.scope,
                "--xa.mass.redis.url=" + REDIS, "--xa.mass.users.seed=" + seed_path.as_uri()], "runtime")
        def ready():
            self.alive(self.runtime)
            try:
                return self.api("GET", "/actuator/health/readiness").get("status") == "UP"
            except (ConnectionError, URLError, TimeoutError):
                return False
        eventually(ready, "Isolated Runtime readiness timed out", 60)
        self.task = self.api("POST", "/api/v1/tasks/rpc", {"projectId": PROJECT, "workerGroupId": GROUP,
            "ownerUserId": "1001", "refill": [{"poolName": "any", "target": {}, "count": 8}]})["taskId"]
        self.worker, self.primary = self.start_worker("one")
        self.record["stage"] = "workload"

    @staticmethod
    def alive(process):
        require(process.poll() is None, f"Fixture process exited ({process.returncode})")
        return True

    def start_worker(self, key):
        ready = self.root / ("ready-" + key + ".json")
        ready.unlink(missing_ok=True)
        proc = self.launch([JAVA, "-Xmx128m", "-XX:ActiveProcessorCount=2", "-cp", os.environ["SHORT_SSE_WORKER_CP"],
                "com.xa.mass.worker.javase.ShortSseWorker", f"http://127.0.0.1:{self.port}", GROUP,
                key, f"http://127.0.0.1:{self.origin}", str(ready)], "worker-" + key)
        def published_id():
            self.alive(proc)
            try:
                return json.loads(ready.read_text(encoding="utf-8"))["workerId"]
            except (FileNotFoundError, PermissionError):
                # On Windows the atomic rename can be visible before the writer releases its handle.
                return None
        wid = eventually(published_id, "Worker identity was not readable", 20)
        def hot():
            states = self.api("POST", f"/api/v1/runtime-view/worker-groups/{GROUP}/workers:scheduling-observe", [wid])
            return states["statesByWorkerId"].get(wid) in ("held-hot", "hot-score-overdue")
        eventually(hot, "Worker not observed HOT", 20)
        self.worker_ids.add(wid)
        return proc, wid

    def metrics(self):
        return self.api("GET", ENDPOINT + "/metrics")

    def open(self, source):
        return Stream(self, source).first()

    def normal(self, source):
        s = self.open(source)
        s.release()
        return s.end()

    def close(self):
        for conn in self.connections:
            conn.close()
        for proc in reversed(self.processes):
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(12)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait(4)
        cleanup(REDIS, self.scope)
        with redis.Redis.from_url(REDIS) as client:
            require(not any(client.scan_iter(match="xa_mass:" + self.scope + ":*", count=100)),
                    "Owned Redis scope is not empty")
        self.record["cleanup"] = True

    def idle(self):
        def observed():
            value = self.metrics()
            return value if value["active"] == value["queuedBytes"] == value["reservedSlots"] == 0 else None
        stats = eventually(observed, "Active calls or pending bytes remain")
        self.record["metrics"] = stats
        return stats

    def firstEvent(self):
        self.normal("first")

    def framingAndIsolation(self):
        self.start_worker("two")
        a, b = self.open("alpha"), self.open("beta")
        b.release()
        second = b.end()
        a.release()
        first = a.end()
        require(first["workerId"] != second["workerId"], "Interleaved streams did not occupy distinct Workers")

    def authorizationAndBinding(self):
        self.start_worker("two")
        self.expect_forbidden("POST", ENDPOINT + "/" + str(uuid.uuid4()), {"taskId": self.task, "source": "denied"})
        require(not (self.root / "denied.requests").exists(), "Unauthorized request reached upstream")
        s = self.open("bound")
        self.expect_forbidden("DELETE", ENDPOINT + "/" + s.id, None)
        before = self.metrics()["bindingsRejected"]
        # A second, genuinely scheduled Item copies the opaque input. It must never open another upstream.
        cloned = {"messageId": str(uuid.uuid4()), "eventCode": "extension.worker.sse.proxy",
                  "workerSelector": {"executorName": "worker.any", "input": {}},
                  "payload": {"streamId": s.requests()[0], "source": "copied"}}
        self.api("POST", f"/api/v1/tasks/{self.task}/items:call",
                 {"items": [cloned], "waitTimeoutMillis": 10}, self.owner)
        eventually(lambda: self.metrics()["bindingsRejected"] > before, "Second dispatch was not rejected", 3)
        require(not (self.root / "copied.requests").exists(), "Copied token opened another upstream")
        s.release()
        s.end()
        require(len(s.requests()) == 1 and self.metrics()["bindingsRejected"] > 0, "Duplicate binding accepted")

    def expect_forbidden(self, verb, path, body):
        try:
            self.api(verb, path, body, self.other)
        except HTTPError as err:
            require(err.code == 403, f"Expected authorization refusal, got HTTP {err.code}")
        else:
            raise AssertionError("Cross-user operation accepted")

    def slowReadAndCancel(self):
        flood = Stream(self, "flood", block=True)
        eventually(lambda: flood.requests(), "Flood did not reach upstream")
        flood.release()
        flood.end(False)
        stats = self.idle()
        require(stats["overflows"] > 0 and 16_384 <= stats["peakStreamBytes"] <= 65_536
                and stats["peakQueuedBytes"] <= 262_144, "Bounded writer overload was not observed")
        for source in ("cancel", "lostexit", "writerlost"):
            self.cancel_recovery(source)

    def primary_state(self):
        observation = self.api("POST", f"/api/v1/runtime-view/worker-groups/{GROUP}/workers:scheduling-observe",
                               [self.primary])
        return observation["statesByWorkerId"][self.primary]

    def cancel_recovery(self, source):
        s = self.open(source)
        def elapsed():
            return round((time.monotonic() - s.opened) * 1000)

        deadline = int((self.root / (source + ".deadline")).read_text())
        drop = source == "lostexit"
        row = self.record.setdefault("executionRecovery", {})[source] = dict(
            workerId=self.primary, originalDeadlineMillis=deadline, firstDataMillis=self.record["firstEventMillis"][source],
            dropExit=drop, beforeCancel=self.primary_state())
        require(row["beforeCancel"] == "held-hot", "Active Worker did not hold an execution lease")
        if source == "writerlost":
            row["clientDisconnectMillis"] = elapsed()
            s.conn.sock.shutdown(socket.SHUT_RDWR)
            s.response.close()
            s.conn.close()
            (self.root / (source + ".nudge")).touch()
        else:
            row["cancelRequestedMillis"] = elapsed()
            for _ in range(2):
                self.api("DELETE", ENDPOINT + "/" + s.id, key=self.owner)
            require(s.end(False).get("reason") == "cancelled", "Cancellation lacked the original terminal")
            row["consumerTerminalMillis"] = elapsed()
        s.require_closed()
        row["upstreamClosedMillis"] = elapsed()
        eventually((self.root / (source + ".aborted")).exists, "Abort did not reach the blocked Handler", 2)
        observed = self.root / (source + ".observed")
        try:
            for _ in range(8):
                require(self.primary_state() == "held-hot" and not observed.exists(), "Worker released before Handler exit")
                time.sleep(.04)
            require(time.time_ns() // 1_000_000 + 1000 < deadline, "Insufficient time for exit control")
        finally:
            row["handlerGateOpenedMillis"] = elapsed()
            (self.root / (source + ".exit")).touch()
        eventually(observed.exists, "No ordinary failure on the original connection after Handler exit", 2)
        row["exitReportObservedMillis"] = elapsed()
        if drop:
            while time.time_ns() // 1_000_000 < deadline - 100:
                held = self.primary_state()
                require(held == "held-hot" or time.time_ns() // 1_000_000 >= deadline - 100,
                        "Missing evidence released the lease early")
                time.sleep(.08)
        eventually(lambda: self.primary_state() == "hot-score-overdue", "Worker did not return to due HOT")
        row["dueMillis"] = elapsed()
        next_stream = self.open("after" + source)
        row["nextFirstDataMillis"] = elapsed()
        row["beforeOriginalDeadline"] = time.time_ns() // 1_000_000 < deadline
        next_stream.release()
        result = next_stream.end()
        row.update(sameWorker=result["workerId"] == self.primary, originalRequests=len(s.requests()),
                   nextTerminal="complete")
        require(row["sameWorker"] and row["originalRequests"] == len(next_stream.requests()) == 1,
                "Recovery changed Worker or replayed a request")
        require(row["beforeOriginalDeadline"] != drop, "Recovery did not distinguish release from lease expiry")
        self.idle()

    def disconnectAndIntegrity(self):
        s = self.open("disconnect")
        self.worker.kill()
        self.worker.wait(5)
        s.end(False)
        s.require_closed()
        self.worker, same = self.start_worker("one")
        require(same == self.primary, "Reconnect lost the Worker identity")
        # Reconnection preserves an outstanding execution hold. Let the original Item settle
        # before admitting the independent gap/tail/digest cases on the same one-Worker fixture.
        def original_settled():
            state = self.api("POST", f"/api/v1/tasks/{self.task}/items:states", [s.message_id], self.owner)
            return state if state[s.message_id].get("band") == "terminal" else None
        self.record["disconnectedItem"] = eventually(original_settled, "Original disconnected Item did not settle", 15)
        for fault in ("gap", "tail", "digest", "result-first"):
            baseline = self.metrics()["receiptsObserved"]
            trial = self.open(fault)
            trial.fault(fault)
            trial.release()
            if fault == "result-first":
                eventually(lambda: self.metrics()["receiptsObserved"] > baseline, "Final Result did not arrive first", 4)
                (self.root / (trial.requests()[0] + ".deliver")).touch()
            terminal = trial.end(fault == "result-first")
            if fault != "result-first":
                expected = {"gap": "sequence", "tail": "deadline", "digest": "receipt"}
                require(terminal.get("reason") == expected[fault], "Unexpected terminal for " + fault)
            if fault == "gap":
                # Sequence rejection can race a completed producer. A detached success cannot
                # be verified. Observe that outcome and recovery before starting a separate fault.
                def disposition():
                    return next((name for name in ("discarded-success", "forwarded-failure")
                                 if (self.root / ("gap." + name)).exists()), None)
                self.record["gapReport"] = eventually(disposition, "Invalid terminal after sequence rejection")
                eventually(lambda: self.primary_state() == "hot-score-overdue", "No recovery after rejected sequence")
                self.record["gapRecoveryMillis"] = round((time.monotonic() - trial.opened) * 1000)
        require(len(s.requests()) == 1, "Disconnected execution replayed upstream")

    def deadlineAndCleanup(self):
        s = self.open("deadline")
        s.end(False)
        s.require_closed()
        require(time.monotonic() - s.opened < 12, "Deadline did not bound HTTP completion")
        require(len(s.requests()) == 1, "Expired Item restarted upstream")
        require(s.message_id, "Missing original Item identity")
        self.record["itemObservation"] = self.api("POST", f"/api/v1/tasks/{self.task}/items:states", [s.message_id], self.owner)
        require(self.normal("afterdeadline")["workerId"] == self.primary, "Worker did not execute the next Item")


CASES = {"firstEvent", "framingAndIsolation", "authorizationAndBinding", "slowReadAndCancel",
         "disconnectAndIntegrity", "deadlineAndCleanup"}


if __name__ == "__main__":
    case = sys.argv[1]
    require(case in CASES, "Unknown acceptance case")
    world = World(case)
    try:
        world.start()
        getattr(world, case)()
        world.idle()
        world.record["stage"] = "completed"
    except BaseException as failure:
        world.record["failure"] = type(failure).__name__
        if getattr(world, "runtime", None) is not None and world.runtime.poll() is None:
            try:
                world.record["metrics"] = world.metrics()
            except (URLError, ConnectionError, TimeoutError):
                pass
        raise
    finally:
        try:
            world.record["upstreamRequestCounts"] = {p.stem: len(p.read_text().splitlines())
                                                     for p in world.root.glob("*.requests")}
            world.close()
        finally:
            (world.root / "summary.json").write_text(json.dumps(world.record, indent=2) + "\n")
            print("Short SSE evidence:", world.root / "summary.json", flush=True)
