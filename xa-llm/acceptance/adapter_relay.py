"""A loopback-only byte relay between the proof Nginx and its own Adapter."""
from contextlib import contextmanager
import select
import socket
import socketserver
from threading import Event, Lock, Thread


class _Tunnel(socketserver.BaseRequestHandler):
    def handle(self):
        relay = self.server
        # Hold only new handshakes until the caller observed the old connection going away.
        if not relay.resume.wait(10):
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
                            body = src.recv(65536)
                            if not body:
                                return
                            (upstream if src is self.request else self.request).sendall(body)
                finally:
                    with relay.lock:
                        relay.active.discard(sockets)
        except OSError:
            # The original stream and subsequent verified dispatch establish the fault verdict.
            return


class _Relay(socketserver.ThreadingTCPServer):
    def __init__(self, adapter):
        self.adapter = adapter
        self.lock, self.resume, self.stopping = Lock(), Event(), Event()
        self.resume.set()
        self.active = set()
        self.connections = 0
        self.selected = None
        super().__init__(("127.0.0.1", 0), _Tunnel)

    def select_only(self):
        # Provider A has not passed its health check. No frame or credential inspection is needed.
        with self.lock:
            if self.connections != 1 or len(self.active) != 1:
                raise RuntimeError("Expected a single physical route for gamma")
            self.selected, = self.active

    def disconnect(self):
        with self.lock:
            if self.connections != 3 or len(self.active) != 3 or self.selected not in self.active:
                raise RuntimeError("The selected gamma route was replaced before fault injection")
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
