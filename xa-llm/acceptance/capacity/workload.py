"""Four independent async SDK consumers. No shared admission queue and no submission retries."""

import asyncio
import array
import contextvars
import fcntl
from hashlib import sha256
import json
import math
import random
import socket
import termios
import ssl
import time

from .provider import CONFIG, PROFILES, SHORT_STREAM, count, fragments

clock = time.monotonic
INTERFERENCE_SECONDS = 12
current = contextvars.ContextVar("request")
TOOL = dict(
    name="submit",
    description="Return the fixture value",
    input_schema=dict(type="object", properties={"value": {"type": "string"}}, required=["value"]),
)


def payload(cid, model, profile, mode):
    p = PROFILES[profile]
    body = dict(
        model=model, max_tokens=8192, stream=True, messages=[dict(role="user", content=f"{cid}:{profile}:{mode}:")]
    )
    if p.get("tool"):
        body.update(tools=[TOOL], tool_choice=dict(type="tool", name="submit"))
    fill = 1024 * p["inputKiB"] - len(json.dumps(body, separators=(",", ":")))
    body["messages"][0]["content"] += "x" * fill
    return body


async def sending(request):
    row = current.get()
    if "wireAt" in row or request.headers.get("x-stainless-retry-count", "0") != "0":
        raise RuntimeError("multiple submissions")
    row.update(wireAt=clock(), input=len(request.content))
    if row["profile"] == SHORT_STREAM:
        request.headers["X-XA-Probe"] = row["cid"]


async def call(client, row):
    import anthropic
    import httpx2 as httpx

    current.set(row)
    cid, mode, profile = row["cid"], row["mode"], row["profile"]
    p = PROFILES[profile]
    model = row["model"]
    row.update(start=clock(), events=0, deltas=0, bytes=0, outcome="incomplete")
    try:
        response = await client.messages.create(**payload(cid, model, profile, mode))
        async with response:
            headers(row, response.response)
            digest = sha256()
            state = []
            async for event in response:
                kind = event.type
                if kind == "ping":
                    continue
                row["events"] += 1
                if kind == "content_block_delta":
                    s = event.delta.partial_json if p.get("tool") else event.delta.text
                    now = clock()
                    row.setdefault("first", now)
                    row["last"] = now
                    row["deltas"] += 1
                    row["bytes"] += len(s)
                    digest.update(s.encode())
                    if mode == "cancel" and row["deltas"] == 1:
                        row.update(outcome="cancel", close=clock())
                        return
                    if mode in ("stall", "slow"):
                        # Bound the interference itself. A TCP receive window of only
                        # a few KiB can take minutes to drain even after reading resumes.
                        await asyncio.sleep(INTERFERENCE_SECONDS if mode == "stall" else 0.12)
                        if mode == "stall" or clock() - row["first"] >= INTERFERENCE_SECONDS:
                            network = response.response.extensions.get("network_stream")
                            sock = network.get_extra_info("socket") if network else None
                            if sock and sock.fileno() >= 0:
                                pending = array.array("i", [0])
                                fcntl.ioctl(sock.fileno(), termios.FIONREAD, pending, True)
                                row.update(
                                    receiveBuffer=sock.getsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF),
                                    queuedOnClient=pending[0],
                                )
                            row.update(outcome=mode + "_close", close=clock())
                            return
                    continue
                state.append(kind)
                if kind == "message_start":
                    row["identity"] = event.message.id == "msg_" + cid and event.message.model == model
                if kind == "content_block_start":
                    row["block"] = event.content_block.type == ("tool_use" if p.get("tool") else "text") and (
                        not p.get("tool")
                        or (event.content_block.name == "submit" and event.content_block.id == "tool_" + cid)
                    )
                if kind == "message_delta":
                    row["reason"] = event.delta.stop_reason
                if kind == "message_stop":
                    row["stop"] = clock()
            if "stop" in row:
                ok = (
                    state
                    == [
                        "message_start",
                        "content_block_start",
                        "content_block_stop",
                        "message_delta",
                        "message_stop",
                    ]
                    and row["identity"]
                    and row["block"]
                    and row["reason"] == ("tool_use" if p.get("tool") else "end_turn")
                    and row["deltas"] == count(p)
                    and digest.digest() == sha256("".join(fragments(cid, p)).encode()).digest()
                )
                row["outcome"] = "complete" if ok else "corrupt"
    except anthropic.APIStatusError as error:
        if row.get("http") != 200:
            headers(row, error.response)
            row["outcome"] = f"http_{error.status_code}"
    except (anthropic.APIError, httpx.HTTPError, asyncio.TimeoutError, ConnectionError) as error:
        row["error"] = type(error).__name__
    finally:
        row["end"] = clock()


def headers(row, response):
    row.update(
        head=clock(),
        http=response.status_code,
        mid=response.headers.get("x-xa-message-id"),
        worker=response.headers.get("x-xa-worker-id"),
    )


def client(base, key, ca, pressure):
    import anthropic
    import httpx2 as httpx

    if not (base.startswith("http://127.0.0.1:") or base.startswith("https://localhost:")):
        raise ValueError("Only internal loopback fixtures are accepted")
    context = ssl.create_default_context(cafile=ca)
    limits = httpx.Limits(max_connections=32, max_keepalive_connections=32, keepalive_expiry=90)
    transport = httpx.AsyncHTTPTransport(
        verify=context,
        limits=limits,
        retries=0,
        trust_env=False,
        socket_options=[(socket.SOL_SOCKET, socket.SO_RCVBUF, 4096)] if pressure else None,
    )
    http = httpx.AsyncClient(
        transport=transport,
        timeout=76,
        follow_redirects=False,
        trust_env=False,
        event_hooks={"request": [sending]},
    )
    return anthropic.AsyncAnthropic(auth_token=key, base_url=base, http_client=http, timeout=76, max_retries=0)


async def batch(index, normal, slow, job):
    start, end = job["start"], job["end"]
    rng = random.Random(CONFIG["seed"] + index)
    rows, active = [], set()
    errors = []
    mix = list(CONFIG["mix"].items())

    def offer(spec, due):
        profile = spec["profile"]
        if profile == "mix":
            profile = rng.choices([x[0] for x in mix], [x[1] for x in mix])[0]
        row = dict(
            cid=f"{job['nonce']}{index}{len(rows):07x}",
            model=spec["model"],
            planned=due,
            profile=profile,
            mode=spec.get("mode", "normal"),
            group=spec["group"],
        )
        rows.append(row)
        if len(active) >= 32:
            row.update(outcome="refused", start=clock())
            return None
        task = asyncio.create_task(call(slow if profile == "pressure" else normal, row))
        active.add(task)

        def finished(t):
            active.discard(t)
            if not t.cancelled() and t.exception():
                errors.append(type(t.exception()).__name__)

        task.add_done_callback(finished)
        return task

    async def closed(spec, slot):
        due = start + spec.get("offset", 0) + slot * 0.001
        await asyncio.sleep(max(0, due - clock()))
        while clock() < end and not errors:
            task = offer(spec, clock())
            if task:
                await task
            else:
                await asyncio.sleep(0.02)
            if spec.get("once"):
                break

    async def paced(spec):
        period = 1.0 / spec["rate"]
        for i in range(index, math.ceil((end - start) * spec["rate"]), 4):
            due = start + period * i
            if due >= end or errors:
                break
            await asyncio.sleep(max(0, due - clock()))
            offer(spec, due)

    jobs = []
    for spec in job["loads"]:
        if "rate" in spec:
            jobs.append(paced(spec))
        else:
            jobs.extend(closed(spec, slot) for slot in range(index, spec["clients"], 4))
    await asyncio.gather(*jobs)
    if active:
        await asyncio.gather(*active)
    if errors:
        raise RuntimeError(errors[0])
    return rows


async def serve(pipe, base, key, ca):
    async with client(base, key, ca, False) as normal, client(base, key, ca, True) as slow:
        pipe.send("ready")
        while (job := pipe.recv()) != "stop":
            pipe.send(await batch(job["index"], normal, slow, job))


def start(pipe, base, key, ca):
    try:
        asyncio.run(serve(pipe, base, key, ca))
    except Exception as error:
        pipe.send({"error": type(error).__name__})
