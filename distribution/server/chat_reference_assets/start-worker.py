"""Wait for the Runtime and one Provider, then exec the standalone Chat Worker."""
import json
import os
from pathlib import Path
import sys
import time
from urllib.error import URLError
from urllib.parse import urljoin
from urllib.request import build_opener, ProxyHandler


def main():
    alias, config_dir, ready = sys.argv[1:]
    if alias not in ("alpha", "beta", "gamma"):
        raise ValueError("Unknown Chat Worker alias")
    config_dir, ready = Path(config_dir), Path(ready)
    ready.unlink(missing_ok=True)
    worker_config = config_dir / f"{alias}.json"
    host = json.loads((config_dir / "host.json").read_text(encoding="utf-8"))
    worker = json.loads(worker_config.read_text(encoding="utf-8"))
    health = urljoin(worker["endpoint"], "/health")
    http = build_opener(ProxyHandler({}))
    deadline = time.monotonic() + 90
    while time.monotonic() < deadline:
        try:
            with http.open(host["runtimeReadiness"], timeout=2), http.open(health, timeout=2) as provider:
                if json.load(provider).get("status") == "ok":
                    break
        except (URLError, TimeoutError, ValueError):
            pass
        time.sleep(1)
    else:
        raise RuntimeError("Runtime or the selected Chat Provider did not become ready")
    java = "/usr/bin/java"
    os.execv(java, [java, "-XX:ActiveProcessorCount=2", "-Xmx128m",
                    "-cp", str(Path(__file__).resolve().parent / "worker/lib/*"),
                    "com.xa.mass.worker.javase.ChatWorker", host["gateway"],
                    f"chat-{alias}", str(worker_config), str(ready)])


if __name__ == "__main__":
    main()
