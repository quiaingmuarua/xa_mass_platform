"""Own a real source or packaged Preview for one Chat proof."""
from contextlib import contextmanager
import importlib.util
import socket


def independent_ports():
    # The Preview derives the Simulator control port from the HTTP port plus four.
    for _ in range(16):
        with socket.socket() as server, socket.socket() as adapter, socket.socket() as host:
            server.bind(("127.0.0.1", 0))
            port = server.getsockname()[1]
            if port > 65531:
                continue
            try:
                host.bind(("127.0.0.1", port + 4))
            except OSError:
                continue
            adapter.bind(("127.0.0.1", 0))
            return port, adapter.getsockname()[1]
    raise RuntimeError("No available Preview port set")


@contextmanager
def preview(root, workspace, url, *, controls=None, upstream_config=None, reference_config=None):
    spec = importlib.util.spec_from_file_location("chat_acceptance_launcher", root / "run_preview.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    port, adapter = independent_ports()
    arguments = [
        "--work-dir", str(workspace), "--java-count", "demo-sim=1", "--java-count", "app-a-sim=1",
        "--java-count", "app-b-sim=1", "--server-port", str(port), "--adapter-port", str(adapter),
        "--redis-url", url,
    ]
    if upstream_config is not None:
        arguments.extend(("--chat-upstream-config", str(upstream_config)))
    if reference_config is not None:
        arguments.extend(("--chat-reference-config", str(reference_config)))
    settings = module.resolve(module.parse_local_arguments(arguments, preview=True), product=root)
    if controls is not None:
        settings["chat_proof_dir"] = controls
    run = module.LocalRun(settings, output=workspace / "run")
    try:
        run.preflight()
        run.start()
        yield module, run
    finally:
        run.close()
