"""Own a real source or packaged Preview for one Chat proof."""
from contextlib import contextmanager
import importlib.util
import json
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
def preview(root, workspace, url, *, controls=None, upstream_config=None, reference_config=None, gateway=None,
            client_proof=False, adapter_port=None):
    spec = importlib.util.spec_from_file_location("chat_acceptance_launcher", root / "run_preview.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    port, adapter = independent_ports() if gateway is None else (gateway.config.runtime_port, gateway.config.adapter_port)
    if adapter_port is not None:
        adapter = adapter_port
    arguments = ["--work-dir", str(workspace), "--server-port", str(port), "--adapter-port", str(adapter), "--redis-url", url]
    runtime = workspace / "external-runtime.yaml"
    config = {}
    if client_proof:
        config["xa.mass.control-plane.database-path"] = str((workspace / "control-plane.sqlite").resolve())
    if gateway is None:
        arguments.extend(("--java-count", "demo-sim=1", "--java-count", "app-a-sim=1", "--java-count", "app-b-sim=1"))
    else:
        config.update({"xa.mass.scenarios.llm.default-model": "qwen3-0.6b",
                       "xa.mass.scenarios.llm.models[0].id": "qwen3-0.6b",
                       "xa.mass.scenarios.llm.models[0].refill-count": 2,
                       "xa.mass.scenarios.llm.models[1].id": "qwen3-1.7b",
                       "xa.mass.scenarios.llm.models[1].refill-count": 1,
                       "xa.mass.worker-endpoints.endpoints.products-websocket.public-uri": gateway.websocket_url})
        if gateway.config.provider_group:
            config["xa.mass.worker-provider.group-id"] = gateway.config.provider_group
        arguments.append("--no-java-workers")
    if config:
        runtime.write_text(json.dumps(config), encoding="utf-8")
        arguments.extend(("--runtime-config", str(runtime)))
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
