"""Start the two reference models with the ports and slot counts declared to the Host."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess

HERE = Path(__file__).resolve().parent


def compose_environment(config):
    providers = config["providers"]
    if set(providers) != {"provider-a", "provider-b"}:
        raise ValueError("Reference Compose requires provider-a and provider-b")
    result, ports, replicas = {}, set(), 0
    for id_, model, prefix in (("provider-a", "qwen3-0.6b", "CHAT_SMALL"), ("provider-b", "qwen3-1.7b", "CHAT_LARGE")):
        p = providers[id_]
        channel = p.get("apiProvider")
        if channel is not None and ("endpoint" in p or channel not in config.get("apiProviders", {})):
            raise ValueError("Check the reference instance apiProvider")
        source = p if channel is None else config["apiProviders"][channel]
        match = re.fullmatch(r"http://127\.0\.0\.1:(\d{1,5})/v1/messages", source["endpoint"])
        if (p.get("models") != [model] or not match or not 1 <= int(match[1]) <= 65535 or int(match[1]) in ports
                or type(p["maxParallel"]) is not int or not 1 <= p["maxParallel"] <= 15_000 - replicas):
            raise ValueError("Invalid reference Provider model, port or slot count")
        ports.add(int(match[1]))
        replicas += p["maxParallel"]
        result.update({prefix + "_PORT": str(int(match[1])), prefix + "_SLOTS": str(p["maxParallel"])})
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", type=Path, default=HERE.parent / "worker-host/worker.example.json")
    parser.add_argument("action", choices=("up", "down", "config"))
    args = parser.parse_args()
    env = compose_environment(json.loads(args.config.read_text(encoding="utf-8")))
    command = ["docker", "compose", "-f", str(HERE / "compose.yaml"), args.action]
    subprocess.run(command + (["--build", "-d"] if args.action == "up" else []), env={**os.environ, **env}, check=True)
