"""Run the standalone, loopback-only provider simulator."""

import argparse
import json
from pathlib import Path
import signal
import sys
import tempfile

from simulator.server import Server


def stop(*_):
    raise KeyboardInterrupt


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=18090)
    parser.add_argument("--status-file", type=Path)
    args = parser.parse_args()
    if not 0 <= args.port <= 65535:
        parser.error("Expected a port between 0 and 65535")
    signal.signal(signal.SIGTERM, stop)
    try:
        with Server(args.port) as server:
            path = args.status_file
            if path:
                with tempfile.NamedTemporaryFile("w", encoding="utf-8", dir=path.parent, delete=False) as out:
                    json.dump(dict(port=server.server_port, baseUrl=server.origin), out)
                Path(out.name).replace(path)
            print(
                f"XA LLM Provider Simulator\nConsole   {server.origin}/\nAPI Base  {server.origin}"
                f"\n/v1/models   /v1/messages   /v1/usage\nArk Base  {server.origin}/api/v3\nSynthetic accounts only. Ctrl+C to stop.",
                flush=True,
            )
            server.serve_forever(poll_interval=0.2)
    except KeyboardInterrupt:
        pass
    except OSError as exc:
        sys.exit(f"Unable to start Provider Simulator on 127.0.0.1:{args.port} ({exc.strerror})")


if __name__ == "__main__":
    main()
