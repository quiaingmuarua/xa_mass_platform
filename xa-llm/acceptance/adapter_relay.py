"""Loopback-only Nginx-to-Adapter fault relay. Never persist headers or frame bodies."""
from contextlib import contextmanager
import select
import socket
import socketserver
from threading import Event, Lock, Thread
import time


class _Tunnel(socketserver.BaseRequestHandler):
    def handle(self):
        relay = self.server
        # Only replacement handshakes wait. The original connections keep draining.
        relay.resume.wait()
        if relay.stopping.is_set():
            return
        try:
            with socket.create_connection(("127.0.0.1", relay.adapter), timeout=3) as upstream:
                self.request.settimeout(3)
                sockets = (self.request, upstream)
                with relay.lock:
                    relay.active.add(sockets)
                    relay.connections += 1
                try:
                    while not relay.stopping.is_set():
                        for src in select.select(sockets, [], [], .25)[0]:
                            direction = "downstream" if src is upstream else "upstream"
                            try:
                                body = src.recv(65536)
                            except ConnectionError:
                                relay.peer_ended(sockets, direction, "read-error")
                                return
                            if not body:
                                relay.peer_ended(sockets, direction, "eof")
                                return
                            if relay.forward(sockets, direction, len(body)):
                                (upstream if src is self.request else self.request).sendall(body)
                finally:
                    with relay.lock:
                        relay.active.discard(sockets)
        except OSError:
            # A forwarding/connect failure is never accepted as peer-initiated silent-loss evidence.
            return


class _Relay(socketserver.ThreadingTCPServer):
    def __init__(self, adapter):
        self.adapter = adapter
        self.lock, self.resume, self.stopping = Lock(), Event(), Event()
        self.resume.set()
        self.active = set()
        self.connections = 0
        self.selected = None
        self.mode = None
        self.started = None
        self.ended = Event()
        self.observation = {}
        super().__init__(("127.0.0.1", 0), _Tunnel)

    def select_only(self):
        # Provider A has not passed its health check. No frame or credential inspection is needed.
        with self.lock:
            if self.connections != 1 or len(self.active) != 1:
                raise RuntimeError("Expected a single physical route for gamma")
            self.selected, = self.active

    def _check_selected(self):
        if self.connections != 3 or len(self.active) != 3 or self.selected not in self.active or self.mode:
            raise RuntimeError("The original gamma route must be present before injection")

    def observe(self, mode):
        if mode not in ("idle", "drop-downstream", "blackhole"):
            raise ValueError("Invalid relay mode")
        with self.lock:
            self._check_selected()
            self.mode = mode
            self.peers = self.active - {self.selected}
            self.started = time.monotonic()
            self.observation = {"mode": mode, "connectionOrdinal": 1,
                                "receivedBytes": {"upstream": 0, "downstream": 0},
                                "droppedBytes": {"upstream": 0, "downstream": 0}}
            if mode != "idle":
                self.resume.clear()
            return self.started

    def original_peers_intact(self):
        with self.lock:
            return len(self.active) == 3 and self.peers <= self.active

    def forward(self, sockets, direction, length):
        with self.lock:
            if sockets is not self.selected or not self.mode:
                return True
            self.observation["receivedBytes"][direction] += length
            if self.mode == "blackhole" or (self.mode == "drop-downstream" and direction == "downstream"):
                self.observation["droppedBytes"][direction] += length
                return False
            return True

    def peer_ended(self, sockets, direction, kind):
        with self.lock:
            if sockets is self.selected and self.mode and not self.stopping.is_set() and not self.ended.is_set():
                self.observation.update(firstEnd=kind, firstEndFrom="gateway" if direction == "upstream" else "adapter",
                                        firstEndMillis=round(1000 * (time.monotonic() - self.started)))
                self.ended.set()

    def evidence(self):
        with self.lock:
            return {k: v.copy() if isinstance(v, dict) else v for k, v in self.observation.items()}

    def disconnect(self):
        with self.lock:
            self._check_selected()
            self.resume.clear()
            for endpoint in self.selected:
                try:
                    endpoint.shutdown(socket.SHUT_RDWR)
                except OSError:
                    # Closing the first endpoint can already have closed the peer.
                    if endpoint.fileno() != -1:
                        raise


@contextmanager
def adapter_relay(adapter):
    with _Relay(adapter) as relay:
        thread = Thread(target=relay.serve_forever, kwargs={"poll_interval": .1})
        thread.start()
        try:
            yield relay
        finally:
            relay.stopping.set()
            relay.resume.set()
            relay.shutdown()
            thread.join()
    if relay.active:
        raise RuntimeError("Adapter tunnels were not cleaned up")
