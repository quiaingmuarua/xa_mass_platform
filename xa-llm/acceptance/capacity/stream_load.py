"""Open-loop, loopback-only Messages load. No client queue beyond the bounded active set."""

import asyncio
import hashlib
import json
import ssl
import time

import aiohttp

from .provider import SHORT_STREAM
from .workload import payload

PROCESSES = 4
IN_FLIGHT = 128
LATE = 0.100
MODELS = ("model-a", "model-b")
clock = time.monotonic
EVENTS = (
    "message_start",
    "content_block_start",
    "content_block_delta",
    "content_block_delta",
    "content_block_stop",
    "message_delta",
    "message_stop",
)


def arrivals(index, rate, start, seconds, processes=PROCESSES):
    # Rotate shard ownership on every group. The global model still alternates.
    for first in range(0, rate * seconds, processes):
        i = first + (index + first // processes) % processes
        if i < rate * seconds:
            yield i, start + i / rate, MODELS[i % 2]


def refusal(delay, active, limit=IN_FLIGHT):
    if delay > LATE:
        return "late"
    if active >= limit:
        return "refused"
    return None


async def events(content):
    # aiohttp's line reader joins arbitrary TCP segments. A final event needs a blank line.
    event, data = None, []
    async for raw in content:
        if not raw.endswith(b"\n"):
            return
        line = raw.rstrip(b"\r\n").decode("utf-8")
        if not line:
            if data:
                obj = json.loads("\n".join(data))
                if not isinstance(obj, dict) or event != obj.get("type"):
                    raise ValueError("SSE type mismatch")
                yield event, obj
            event, data = None, []
        elif line.startswith("event:"):
            event = line[6:].strip()
        elif line.startswith("data:"):
            data.append(line[5:].lstrip(" "))


async def stream(content, row):
    digest = hashlib.sha256()
    async for kind, obj in events(content):
        if kind == "ping":
            continue
        if kind == "error" and row["events"] < len(EVENTS):
            row["outcome"] = "sse_error"
            return
        n = row["events"]
        if n >= len(EVENTS) or kind != EVENTS[n]:
            raise ValueError("Bad event order")
        row["events"] += 1
        if kind.startswith("content_block_") and obj["index"] != 0:
            raise ValueError("Bad block index")
        if kind == "message_start":
            message = obj["message"]
            row["identity"] = (
                message["model"] == row["model"]
                and message["id"] == "msg_" + row["cid"]
                and message["role"] == "assistant"
                and message["type"] == "message"
            )
        elif kind == "content_block_start":
            row["block"] = obj["content_block"] == {"type": "text", "text": ""}
        elif kind == "content_block_delta":
            now = clock()
            row.setdefault("first", now)
            row["gap"] = max(row.get("gap",0), now - row.get("last",now))
            row["last"] = now
            piece = obj["delta"]["text"].encode("utf-8")
            if obj["delta"]["type"] != "text_delta" or len(piece) != 64:
                raise ValueError("Bad text delta")
            digest.update(piece)
            row["bytes"] += len(piece)
            row["deltas"] += 1
        elif kind == "message_delta":
            row["reason"] = obj["delta"]["stop_reason"]
        elif kind == "message_stop":
            row["stop"] = clock()
    if "stop" in row:
        expected = b"".join(
            hashlib.sha256(f"{row['cid']}:{i}".encode()).hexdigest().encode() for i in range(2)
        )
        if not (
            row["identity"]
            and row["block"]
            and row["reason"] == "end_turn"
            and digest.digest() == hashlib.sha256(expected).digest()
        ):
            raise ValueError("Bad stream content")
        row["outcome"] = "complete"


async def writing(session, ctx, params):
    row = ctx.trace_request_ctx
    if "wireAt" in row:
        raise RuntimeError("Repeated submission")
    row["wireAt"] = clock()


async def call(client, target, row):
    row.update(start=clock(), events=0, deltas=0, bytes=0, outcome="incomplete")
    if row["start"] - row["planned"] > LATE:
        row.update(outcome="late", end=row["start"])
        return
    url, key = target
    body = json.dumps(
        payload(row["cid"], row["model"], SHORT_STREAM, "normal"), separators=(",", ":")
    ).encode()
    if len(body) != 1024:
        raise RuntimeError("Unexpected wire size")
    await request(client, (url, key), row, body, stream)


async def request(client, target, row, body, parse, session=None):
    url, key = target
    row["input"] = len(body)
    auth = {
        "Authorization": "Bearer " + key,
        "X-XA-Probe": row["cid"],
        "anthropic-version": "2023-06-01",
        "Content-Type": "application/json",
        "Accept": "text/event-stream",
        "Accept-Encoding": "identity",
    }
    if session:
        auth.update({"User-Agent": "claude-cli/xa-nightly", "x-claude-code-session-id": session})
    try:
        async with client.post(
            url + "/v1/messages", data=body, headers=auth, allow_redirects=False, trace_request_ctx=row
        ) as response:
            row.update(
                head=clock(),
                http=response.status,
                selection=response.headers.get("x-xa-selection"),
                mid=response.headers.get("x-xa-message-id"),
                worker=response.headers.get("x-xa-worker-id"),
            )
            if response.status != 200:
                row["outcome"] = f"http_{response.status}"
                await response.read()
            elif response.content_type != "text/event-stream":
                row["outcome"] = "corrupt"
            else:
                return await parse(response.content, row)
    except (aiohttp.ClientError, TimeoutError, ConnectionError) as exc:
        row["error"] = type(exc).__name__
        if isinstance(exc, TimeoutError):
            row["outcome"] = "client_timeout"
    except (ValueError, TypeError, KeyError, AttributeError):
        row["outcome"] = "corrupt"
    finally:
        row["end"] = clock()


async def batch(index, client, gateway, job):
    rate = job["loads"][0]["rate"]
    rows, active = [], set()
    direct = job.get("direct", {})
    if any(not url.startswith("http://127.0.0.1:") for targets in direct.values() for url, _ in targets):
        raise ValueError("Expected loopback origins")
    seconds = round(job["end"] - job["start"])
    async with asyncio.TaskGroup() as group:
        for i, due, model in arrivals(index, rate, job["start"], seconds, job.get("processes", PROCESSES)):
            await asyncio.sleep(max(0, due - clock()))
            now = clock()
            row = dict(
                cid=f"{job['nonce']}{i:08x}",
                model=model,
                group=model,
                profile=SHORT_STREAM,
                planned=due,
                start=now,
                offered=now,
            )
            rows.append(row)
            rejected = refusal(now - due, len(active), job.get("inFlight", IN_FLIGHT))
            if rejected:
                row["outcome"] = rejected
                continue
            targets = direct.get(model)
            target = targets[(i // len(MODELS)) % len(targets)] if targets else gateway
            task = group.create_task(call(client, target, row))
            active.add(task)
            task.add_done_callback(active.discard)
    return rows


async def serve(pipe, base, key, ca, limit):
    if not base.startswith("https://localhost:"):
        raise ValueError("Expected loopback gateway")
    trace = aiohttp.TraceConfig()
    trace.on_request_headers_sent.append(writing)
    conn = aiohttp.TCPConnector(
        limit=limit, ssl=ssl.create_default_context(cafile=ca), keepalive_timeout=90
    )
    async with aiohttp.ClientSession(
        connector=conn,
        trust_env=False,
        trace_configs=[trace],
        timeout=aiohttp.ClientTimeout(total=76, ceil_threshold=100),
    ) as client:
        pipe.send("ready")
        while (job := pipe.recv()) != "stop":
            if "kind" in job:
                from .journey import generate
                pipe.send(await generate(client, base, key, job))
            else:
                pipe.send(await batch(job["index"], client, (base, key), job))


def start(pipe, base, key, ca, limit=IN_FLIGHT):
    asyncio.run(serve(pipe, base, key, ca, limit))
