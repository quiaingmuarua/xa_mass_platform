"""Ephemeral loopback-only HTTPS origin for built-in Host proofs."""

from contextlib import contextmanager
from http.server import ThreadingHTTPServer
from pathlib import Path
import socket
import ssl
import subprocess
import threading

from messages_proof import check

IP = "11.10.10.42"


def isolated_network():
    check(
        socket.if_nameindex() == [(1, "lo")] and not Path("/proc/net/route").read_text().splitlines()[1:],
        "Run only in a new private network namespace without routes",
    )
    subprocess.run(["ip", "link", "set", "lo", "up"], check=True)
    subprocess.run(["ip", "addr", "add", IP + "/32", "dev", "lo"], check=True)


@contextmanager
def serve(gate, handler, hold, *hosts, bind=IP):
    san = ",".join("DNS:" + host for host in hosts)
    cert, ext = gate.directory / "official.crt", gate.directory / "official.ext"
    ext.write_text(f"subjectAltName={san}\nextendedKeyUsage=serverAuth\n")
    gate._openssl(
        "x509",
        "-req",
        "-in",
        str(gate.directory / "server.csr"),
        "-CA",
        str(gate.ca_file),
        "-CAkey",
        str(gate.directory / "ca.key"),
        "-CAcreateserial",
        "-days",
        "1",
        "-extfile",
        str(ext),
        "-out",
        str(cert),
    )
    with ThreadingHTTPServer((bind, 443), handler) as server:
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.load_cert_chain(cert, gate.directory / "server.key")
        server.socket = tls.wrap_socket(server.socket, server_side=True)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield
        finally:
            hold.set()
            server.shutdown()
            thread.join(5)
