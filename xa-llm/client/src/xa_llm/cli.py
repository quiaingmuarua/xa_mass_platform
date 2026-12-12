import argparse
import json
import queue
import signal
import sys
import threading
import time

from .client import Client
from .errors import AdmissionError, ClientError, ConfigurationError, ProtocolError, TransportError


class _Parser(argparse.ArgumentParser):
    def error(self, message):
        # argparse includes the rejected argument verbatim, which could be a misplaced key.
        self.print_usage(sys.stderr)
        self.exit(2, "Invalid arguments. Use --help and provide credentials via the environment.\n")


def _diagnostic(*parts):
    print(*parts, file=sys.stderr, flush=True)


def _emit(event, turn, args, started):
    if args.json:
        row = dict(type=event.type, turnId=turn.turn_id, messageId=turn.message_id, **event.payload)
        if event.type in ("complete", "error"):
            row.update(elapsedMillis=turn.result.elapsed_ms, firstDataMillis=turn.result.first_data_ms)
        print(json.dumps(row, ensure_ascii=False), flush=True)
    elif event.type == "data":
        if args.trace and event.payload["seq"] == 1:
            _diagnostic("client", round(1000 * (time.monotonic() - started)), "ms  first_data")
        print(event.data, end="", flush=True)
    elif args.trace and event.type == "trace":
        frame = event.payload
        details = " ".join(f"{k}={frame[k]}" for k in ("workerId", "provider", "status", "cause") if k in frame)
        _diagnostic("server", frame["atMs"], "ms ", frame["stage"], details)


def _infer(client, args):
    prompt = args.prompt if args.prompt is not None else sys.stdin.read(4097)
    model = args.model if args.model is not None else client.models().default_model
    turn = client.infer([{"role": "user", "content": prompt}], model=model)
    _diagnostic("Turn", turn.turn_id)
    if args.trace:
        _diagnostic("Model", model)
    inbox = queue.Queue(maxsize=64)
    interrupted = False

    def interrupt(*_):
        nonlocal interrupted
        if interrupted:
            raise KeyboardInterrupt
        interrupted = True

    def read():
        try:
            with turn:
                for event in turn:
                    inbox.put(event)
        except ClientError as exc:
            inbox.put(exc)
        finally:
            inbox.put(None)

    # Keep reading the original stream during DELETE. A second interrupt can exit
    # immediately even when the POST is still blocked in a socket read.
    started = time.monotonic()
    previous = signal.signal(signal.SIGINT, interrupt)
    try:
        threading.Thread(target=read, daemon=True).start()
        stop_until = None
        sent = False
        while True:
            if interrupted and turn.result is None:
                if stop_until is None:
                    stop_until = time.monotonic() + 5
                if time.monotonic() >= stop_until:
                    raise TransportError("Stop outcome not observed before local timeout")
                if not sent and turn.message_id is not None:
                    sent = True
                    try:
                        turn.cancel()
                        _diagnostic("Stop acknowledged, waiting for stream terminal")
                    except ClientError as exc:
                        _diagnostic("Stop request failed", exc)
            try:
                event = inbox.get(timeout=0.1)
            except queue.Empty:
                continue
            if event is None:
                break
            if isinstance(event, ClientError):
                raise event
            _emit(event, turn, args, started)
    finally:
        signal.signal(signal.SIGINT, previous)
    result = turn.result
    if result is None:
        raise ProtocolError("No turn verdict")
    if args.trace:
        _diagnostic("client", result.elapsed_ms, "ms ", result.outcome)
        _diagnostic("Worker", result.worker_id or "unknown", " Provider", result.provider or "unknown")
        _diagnostic("Chunks", result.chunks, " UTF-8 bytes", result.bytes,
                    " SHA-256", "verified" if result.sha256 else "unavailable")
    if result.reason:
        _diagnostic("Incomplete", result.reason)
        return 3
    return 0


def main():
    parser = _Parser(prog="xa-llm", description="Use an authorized XA Mass Chat Runtime")
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("models", help="List configured models")
    commands.add_parser("cancel", help="Request Stop for your active turn").add_argument("turn_id")
    infer = commands.add_parser("infer", help="Stream one response")
    infer.add_argument("--model", help="Model ID (default from catalog)")
    infer.add_argument("--prompt", help="User text (default: stdin)")
    mode = infer.add_mutually_exclusive_group()
    mode.add_argument("--trace", action="store_true", help="Show execution evidence on stderr")
    mode.add_argument("--json", action="store_true", help="Emit JSON Lines on stdout")
    args = parser.parse_args()
    try:
        client = Client.from_env()
        if args.command == "models":
            catalog = client.models()
            for model in catalog.models:
                print(model + (" (default)" if model == catalog.default_model else ""))
        elif args.command == "cancel":
            client.cancel(args.turn_id)
            _diagnostic("Stop acknowledged. Check the original stream for its terminal.")
        else:
            return _infer(client, args)
        return 0
    except KeyboardInterrupt:
        return 130
    except ClientError as exc:
        _diagnostic(type(exc).__name__, exc)
        return {ConfigurationError: 2, AdmissionError: 4, ProtocolError: 5, TransportError: 6}[type(exc)]


if __name__ == "__main__":
    sys.exit(main())
