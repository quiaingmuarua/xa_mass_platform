"""Synthetic Messages origin in its own process. Retain counts and monotonic times only."""

import asyncio
import hashlib
import json
import math
from pathlib import Path
import time

CONFIG = json.loads(Path(__file__).with_name("profiles.json").read_text())
PROFILES = dict(CONFIG["profiles"])
SHORT_STREAM = "short-stream-v1"
PROFILES[SHORT_STREAM] = dict(inputKiB=1, firstMs=1, durationMs=8, hz=250, size=64, count=2)
for kb in (4, 128):
    PROFILES[f"context{kb}"] = dict(PROFILES["standard"], inputKiB=kb)
for name, hz in (("low", 5), ("high", 80)):
    # 1.7s at 5Hz would give 8.5 events. Use a common 1.6s delivery interval instead.
    PROFILES[name] = dict(PROFILES["standard"], hz=hz, size=5120 // hz, count=hz * 8 // 5)
PROFILES["medium"] = dict(PROFILES["standard"], count=32)
for duration in (2, 10, 30):
    for hz in (1, 20):
        PROFILES[f"hold{duration}-{hz}"] = dict(
            PROFILES["standard"], durationMs=duration * 1000, firstMs=500, hz=hz
        )
clock = time.monotonic


def count(p):
    return p.get("count", math.ceil((p["durationMs"] - p["firstMs"]) * p["hz"] / 1000))


def fragments(cid, p):
    """An independently checkable payload unique to both call and ordinal."""
    for i in range(count(p)):
        raw = (hashlib.sha256(f"{cid}:{i}".encode()).hexdigest() * math.ceil(p["size"] / 64))[: p["size"]]
        if p.get("tool"):
            if i == 0:
                raw = '{"value":"' + raw[10:]
            if i == count(p) - 1:
                raw = raw[:-2] + '"}'
        yield raw


def frame(kind, **values):
    data = json.dumps(dict(type=kind, **values), separators=(",", ":"))
    return f"event: {kind}\ndata: {data}\n\n".encode()


async def stream(writer, reader, cid, model, profile, row):
    p = PROFILES[profile] if isinstance(profile, str) else profile
    tool = p.get("tool")
    writer.write(b"HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Type: text/event-stream\r\n\r\n")

    def send(kind, **fields):
        raw = frame(kind, **fields)
        writer.write(raw)
        row["events"] += 1
        row["bytes"] += len(raw)

    send(
        "message_start",
        message=dict(
            id="msg_" + cid,
            model=model,
            type="message",
            role="assistant",
            content=[],
            stop_reason=None,
            stop_sequence=None,
            usage=dict(input_tokens=1, output_tokens=0),
        ),
    )
    block = (
        dict(type="tool_use", name=p.get("toolName", "submit"), input={}, id="tool_" + cid) if tool else dict(type="text", text="")
    )
    send("content_block_start", index=0, content_block=block)
    await writer.drain()
    start = row["at"]
    # The Host sends the entire body and never pipelines. EOF is a consumer departure.
    departure = asyncio.create_task(reader.read(1))
    try:

        async def until(due):
            remaining = due - clock()
            if remaining > 0:
                await asyncio.wait([departure], timeout=remaining)
            if departure.done():
                raise ConnectionAbortedError()

        for i, piece in enumerate(fragments(cid, p)):
            due = start + p["firstMs"] / 1000 + i / p["hz"]
            await until(due)
            delta = (
                dict(type="input_json_delta", partial_json=piece) if tool else dict(type="text_delta", text=piece)
            )
            send("content_block_delta", index=0, delta=delta)
            sent = clock()
            row.setdefault("first", sent)
            row["last"] = sent
            row["lag"] = max(row["lag"], sent - due)
            row["deltas"] += 1
            await writer.drain()
            row["block"] = max(row["block"], clock() - sent)
        await until(start + p["durationMs"] / 1000)
        send("content_block_stop", index=0)
        send(
            "message_delta",
            delta=dict(stop_reason="tool_use" if tool else "end_turn", stop_sequence=None),
            usage=dict(output_tokens=count(p)),
        )
        send("message_stop")
        await writer.drain()
    finally:
        departure.cancel()
        await asyncio.gather(departure, return_exceptions=True)


async def serve(pipe, models, key):
    rows, active = {}, set()
    errors = []
    loop = asyncio.get_running_loop()
    done = asyncio.Event()

    async def connection(reader, writer):
        row = None
        try:
            headers = (await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), 8)).decode("ascii").split("\r\n")
            fields = {k.lower(): v.strip() for k, v in (line.split(":", 1) for line in headers[1:] if line)}
            size = int(fields["content-length"])
            if (
                not headers[0].startswith("POST /v1/messages ")
                or not 0 < size <= 262144
                or fields.get("authorization") != "Bearer " + key
                or "x-api-key" in fields
            ):
                raise ValueError("untrusted origin request")
            data = json.loads(await asyncio.wait_for(reader.readexactly(size), 8))
            at = clock()
            if "metadata" in data:
                from .journey import check_input
                cid, profile = check_input(data)
                mode = "normal"
            else:
                cid, profile, mode, _ = data["messages"][0]["content"].split(":", 3)
                if profile not in PROFILES:
                    raise ValueError("unknown profile")
            model = data["model"]
            if model not in models or cid in rows or not data["stream"]:
                raise ValueError("duplicate or incompatible execution")
            active.add(cid)
            row = rows[cid] = dict(
                model=model,
                at=at,
                input=size,
                concurrent=len(active),
                bytes=0,
                events=0,
                deltas=0,
                lag=0,
                block=0,
                outcome="failed",
            )
            if mode == "reject":
                writer.write(b"HTTP/1.1 429 Too Many Requests\r\nConnection: close\r\nContent-Length: 0\r\n\r\n")
                await writer.drain()
                row["outcome"] = "rejected"
            else:
                await asyncio.wait_for(stream(writer, reader, cid, model, profile, row), 65)
                row["outcome"] = "complete"
        except (ConnectionError, asyncio.IncompleteReadError):
            if row:
                row["outcome"] = "disconnected"
        except Exception as error:
            errors.append(type(error).__name__)
        finally:
            if row:
                row["end"] = clock()
                active.remove(cid)
            writer.close()

    def control():
        try:
            command = pipe.recv()
        except EOFError:
            done.set()
            return
        if command == "stop":
            done.set()
        elif command == "collect" and not active:
            pipe.send((rows, errors))
            rows.clear()
            errors.clear()
        else:
            pipe.send(len(active))

    async with await asyncio.start_server(connection, "127.0.0.1", 0, backlog=512) as server:
        loop.add_reader(pipe.fileno(), control)
        pipe.send(f"http://127.0.0.1:{server.sockets[0].getsockname()[1]}")
        await done.wait()
        loop.remove_reader(pipe.fileno())


def start(pipe, models, key):
    asyncio.run(serve(pipe, models, key))
