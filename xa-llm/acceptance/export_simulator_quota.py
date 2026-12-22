"""Publish one simulated account's observations to XA LLM's existing local snapshot source."""

import argparse
from datetime import datetime
from http.client import HTTPConnection, HTTPException
import json
import math
from pathlib import Path
import re
import sys
import tempfile
import time


def require(condition):
    if not condition:
        raise ValueError("Invalid simulator response or binding")


def timestamp(value):
    require(isinstance(value, str) and value.endswith("Z"))
    return datetime.fromisoformat(value[:-1] + "+00:00")


def number(value):
    require(type(value) is int and 0 <= value <= 10**9)
    return value


def snapshot(data, host, provider):
    require(
        isinstance(data, dict)
        and re.fullmatch(r"[A-Za-z0-9_-]{1,64}", provider)
        and re.fullmatch(r"[A-Za-z0-9_.-]{1,128}", host)
    )
    observed = timestamp(data.get("observedAt"))
    result = dict(schemaVersion=1, hostKey=host, providerId=provider, observedAt=data["observedAt"], windows=[])
    if data.get("mode") == "balance":
        reference = number(data.get("reference"))
        require(reference > 0)
        result["balance"] = dict(remaining=number(data.get("balance")), reference=reference)
    elif data.get("mode") == "quota_limited":
        ids = set()
        rows = data.get("rate_limits")
        require(isinstance(rows, list) and 1 <= len(rows) <= 3)
        for row in rows:
            require(isinstance(row, dict))
            name = row.get("window")
            require(name in ("5h", "1d", "7d") and name not in ids)
            ids.add(name)
            limit, used, remaining = (number(row.get(k)) for k in ("limit", "used", "remaining"))
            require(limit > 0 and used + remaining == limit and timestamp(row.get("reset_at")) > observed)
            result["windows"].append(
                dict(
                    id={"5h": "5h", "1d": "daily", "7d": "weekly"}[name],
                    limit=limit,
                    remaining=remaining,
                    resetAt=row["reset_at"],
                )
            )
    else:
        raise ValueError("No supported limit for this account")
    return result


def publish(args):
    with args.key_file.open("rb") as source:
        raw = source.read(65)
    require(len(raw) <= 64)
    key = raw.decode("ascii").rstrip("\r\n")
    require(re.fullmatch(r"sk-fake-(?:pro-a|pro-b|max|free|balance|exhausted)", key))
    conn = HTTPConnection("127.0.0.1", args.port, timeout=3)
    try:
        conn.request("GET", "/v1/usage", headers={"Authorization": "Bearer " + key})
        response = conn.getresponse()
        require(response.status == 200)
        raw = response.read(65537)
        require(len(raw) <= 65536)
        data = snapshot(json.loads(raw), args.host_key, args.provider_id)
    finally:
        conn.close()
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile("w", dir=args.output.parent, encoding="utf-8", delete=False) as temp:
        json.dump(data, temp)
    try:
        Path(temp.name).replace(args.output)
    finally:
        Path(temp.name).unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default="http://127.0.0.1:18090")
    parser.add_argument("--key-file", type=Path, required=True)
    parser.add_argument("--host-key", required=True)
    parser.add_argument("--provider-id", required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--interval", type=float, help="seconds between reads, omit to publish once")
    args = parser.parse_args()
    match = re.fullmatch(r"http://127\.0\.0\.1:([1-9][0-9]{0,4})/?", args.base_url)
    if not match or int(match[1]) > 65535 or args.key_file.resolve() == args.output.resolve():
        parser.error("Use a loopback simulator and a distinct snapshot file")
    args.port = int(match[1])
    if args.interval is not None and (not math.isfinite(args.interval) or not 0.1 <= args.interval <= 3600):
        parser.error("Use an interval between 0.1 and 3600 seconds")
    failed = False
    while True:
        try:
            publish(args)
            failed = False
        except (ValueError, HTTPException, OSError, RecursionError):
            if not failed:
                print(
                    "Snapshot unavailable. Check simulator, account limits, binding and output.", file=sys.stderr
                )
            failed = True
        if args.interval is None:
            return int(failed)
        time.sleep(args.interval)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        pass
