"""Observe transient and retained writes on a Redis process owned by this proof."""
from collections import Counter
from contextlib import contextmanager
from pathlib import Path
import secrets
import socket
import subprocess
import threading
import time

import redis


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


@contextmanager
def isolated_redis(directory: Path, image=None, *, budget=None):
    """Never attach MONITOR to a supplied URI or an existing Preview database."""
    process, container = None, None
    try:
        if image:
            limits = budget.redis_options if budget else ()
            container = subprocess.check_output(
                ["docker", "run", "--rm", "-d", "-p", "127.0.0.1::6379", *limits, image,
                 "redis-server", "--save", "", "--appendonly", "no"], text=True).strip()
            if budget:
                budget.verify_redis(container)
            published = subprocess.check_output(["docker", "port", container, "6379/tcp"], text=True).strip()
            host, port = published.rsplit(":", 1)
            if host != "127.0.0.1":
                raise RuntimeError("Proof Redis port must be private")
        else:
            port = free_port()
            process = subprocess.Popen(["redis-server", "--port", str(port), "--bind", "127.0.0.1",
                                        "--save", "", "--appendonly", "no", "--dir", str(directory)],
                                       stdout=subprocess.DEVNULL, stderr=subprocess.STDOUT)
        url = f"redis://127.0.0.1:{port}/15"
        with redis.Redis.from_url(url, socket_connect_timeout=1) as client:
            end = time.monotonic() + 15
            while True:
                try:
                    if client.ping():
                        break
                except redis.ConnectionError:
                    pass
                if (process and process.poll() is not None) or time.monotonic() > end:
                    raise RuntimeError("Private Redis startup failed")
                time.sleep(.05)
            if process and client.info("server").get("process_id") != process.pid:
                raise RuntimeError("Redis process identity mismatch")
            if client.dbsize():
                raise RuntimeError("Expected empty proof database")
            yield client, url
    finally:
        if process:
            process.terminate()
            process.wait(8)
        if container:
            subprocess.run(["docker", "stop", container], check=True, stdout=subprocess.DEVNULL)


class RedisWitness:
    """Keep only counters. Commands, application messages and keys never leave the observer."""
    def __init__(self, client, markers, summary, *, collect_only=False):
        self.collect_only = collect_only
        self.client = client
        self.markers = dict(markers)
        self.summary = summary
        self.hits = Counter()
        self.commands = Counter()
        self.guard = threading.Lock()
        self.control = secrets.token_hex(24)
        self.stop_token = secrets.token_hex(24)
        self.positive = threading.Event()
        self.stopped = threading.Event()
        self.error = None

    def add_credentials(self, credentials):
        with self.guard:
            self.markers.update(credentials)

    def __enter__(self):
        self.monitor = self.client.monitor()
        self.monitor.__enter__()
        self.thread = threading.Thread(target=self._read, name="private-redis-witness", daemon=True)
        self.thread.start()
        try:
            # The full control value exists only inside a Lua write; it is deleted
            # within the same operation and cannot be found by an end-of-run scan.
            split = len(self.control) // 2
            self.client.eval("redis.call('SET',KEYS[1],ARGV[1]..ARGV[2]); return redis.call('UNLINK',KEYS[1])",
                             1, "test_chat_monitor_control", self.control[:split], self.control[split:])
            if not self.positive.wait(5):
                raise RuntimeError("Redis observer missed the transient Lua positive control")
            return self
        except BaseException:
            self._close()
            raise

    def _read(self):
        try:
            for observation in self.monitor.listen():
                command = observation["command"]
                op = command.partition(" ")[0].upper()
                if op == "ECHO" and self.stop_token in command:
                    self.stopped.set()
                    return
                self.commands[op] += 1
                if observation["client_type"] == "lua" and op == "SET" and self.control in command:
                    self.positive.set()
                with self.guard:
                    for category, marker in self.markers.items():
                        if marker in command:
                            self.hits[category] += 1
        except Exception as error:
            self.error = type(error).__name__

    def _close(self):
        try:
            self.client.echo(self.stop_token)
            self.stopped.wait(5)
        finally:
            self.monitor.__exit__(None, None, None)
            self.thread.join(5)

    def _seal(self):
        self._close()
        self.monitor = None
        self.summary.update(positiveControl=self.positive.is_set(),
                            complete=self.stopped.is_set() and not self.thread.is_alive() and not self.error,
                            observedCommands=self.commands.total(), hashWrites=self.commands["HSET"],
                            hitCounts={category: self.hits[category] for category in self.markers})

    def finish(self, *, require_writes=True):
        """Seal setup evidence before taking timing samples without MONITOR."""
        if self.monitor is None:
            return
        self._seal()
        if self.collect_only:
            return  # The Java gateway-only consumer validates the sealed counters after cleanup.
        if not self.summary["complete"] or self.hits:
            raise AssertionError("Redis privacy witness failed; inspect only the safe hit counters")
        if require_writes and not self.commands["HSET"]:
            raise AssertionError("Redis observer saw no Runtime hash writes")

    def __exit__(self, kind, error, tb):
        self.finish(require_writes=kind is None)
