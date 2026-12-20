"""Fixed task arrivals, causal Messages continuations and a stateless origin oracle."""

import asyncio
import gc
import json
import os
import random
import time

from . import provider, stream_load

SPEC = provider.CONFIG["delivery"]
TASKS = SPEC["tasks"]
TOOLS = ("read_file", "search", "read_log", "compare")
CLOCK = time.monotonic


def start_helper(pipe, start, *args):
    """Exclude imports from repeated full collections in these disposable children."""
    from .budget import PLACEMENT
    if start is stream_load.start:
        os.sched_setaffinity(0, PLACEMENT["load0"])
    elif start is provider.start:
        os.sched_setaffinity(0, PLACEMENT["origin-remote"])
    else:
        raise RuntimeError("Unknown delivery helper")
    gc.collect()
    gc.freeze()
    start(pipe, *args)


def schedule(job):
    """All positions are known before execution. A follow-up stays on the same generator."""
    start, nonce, shards = job["start"], job["nonce"], job["processes"]
    if job["kind"] == "short":
        for i, due, _ in stream_load.arrivals(
            job["index"], job["rate"], start, round(job["end"] - start), shards
        ):
            yield f"{nonce}-{i}", due, None, None, i
        return
    rng = random.Random(provider.CONFIG["seed"])
    rate = job["rate"]
    count = (job["seconds"] + 2 * job["guard"]) * rate
    # Half of the simple questions continue an earlier conversation after think time.
    gap = shards * max(1, round(rate * 8 / (5 * shards)))
    for group in range((count + job["recovery"] * (1 if job["speed"] == 10 else 10)) // 5):
        kinds = [0, 1, 1, 1, 2]
        rng.shuffle(kinds)
        if group % shards != job["index"]:
            continue
        for offset, kind in enumerate(kinds):
            number = group * 5 + offset
            due = (
                start + min(number, count) / rate + max(0, number - count) / (1 if job["speed"] == 10 else 10)
            )
            parent = group - gap if kind == 0 and (group // gap) % 2 else None
            yield f"{nonce}-{group}-{offset}", due, kind, parent, group


def encode(value):
    return json.dumps(value, separators=(",", ":")).encode()


def timing(cid, phase):
    # Exclude the random, per-run privacy marker. Keep all timing choices replayable.
    position = cid.rsplit("/", 1)[-1].rsplit("-", 2)[-2:]
    return random.Random(f"{provider.CONFIG['seed']}:{phase}:{position}")


def profile(cid):
    _, kind, step, factor = cid.rsplit(".", 3)
    spec = TASKS[int(kind)]
    i, speed = int(step), int(factor)
    if speed not in (1, 10) or not 0 <= i < len(spec["rounds"]):
        raise ValueError("Invalid task step")
    tool = i < len(spec["rounds"]) - 1
    return dict(
        firstMs=timing(cid, "first").randint(150, 800) / speed,
        durationMs=spec["rounds"][i] * 1000 / speed,
        hz=20,
        size=64,
        tool=tool,
        toolName=TOOLS[i] if tool else None,
    )


def answer(cid, spec):
    text = "".join(provider.fragments(cid, spec))
    if spec["tool"]:
        return dict(type="tool_use", id="tool_" + cid, name=spec["toolName"], input=json.loads(text))
    return dict(type="text", text=text)


def tool_history(block):
    return [
        dict(role="assistant", content=[block]),
        dict(
            role="user",
            content=[
                dict(type="tool_result", tool_use_id=block["id"], content="fixture-result-" + block["id"])
            ],
        ),
    ]


def initial(task, kind):
    spec = TASKS[kind]
    text = f"{task} {spec['name']} inspect the fixture project. "
    return dict(role="user", content=text.ljust(spec["inputKiB"] * 1024, "x"))


def check_input(body):
    """Reconstruct the expected transcript independently, including after a Provider switch."""
    cid = body["metadata"]["user_id"]
    task, kind, step, speed = cid.rsplit(".", 3)
    spec = profile(cid)
    expected = [initial(task, int(kind))]
    if "/" in task:
        previous, current = task.split("/")
        prior = f"{previous}.0.0.{speed}"
        expected = [
            initial(previous, 0),
            dict(role="assistant", content=[answer(prior, profile(prior))]),
            initial(current, 0),
        ]
    for i in range(int(step)):
        prev = f"{task}.{kind}.{i}.{speed}"
        expected.extend(tool_history(answer(prev, profile(prev))))
    if body["messages"] != expected:
        raise ValueError("Wrong history or tool result")
    return cid, spec


def request_body(cid, model, history):
    spec = profile(cid)
    body = dict(model=model, max_tokens=8192, stream=True, messages=history, metadata=dict(user_id=cid))
    if spec["tool"]:
        body["tools"] = [
            dict(
                name=spec["toolName"],
                description="Inspect a fixture",
                input_schema=dict(type="object", properties={"value": {"type": "string"}}),
            )
        ]
    data = encode(body)
    if len(data) > 262144:
        raise ValueError("Script exceeds the origin budget")
    return data


def precheck(model):
    # Bound the longest task IDs and serialize every possible turn before starting the experiment.
    sizes = {}
    for kind, template in enumerate(TASKS):
        task = "a" * 64
        history = [initial(task, kind)]
        lengths = sizes[template["name"]] = []
        for cid in rounds(task, kind, 1):
            data = request_body(cid, model, history)
            check_input(json.loads(data))
            lengths.append(len(data))
            block = answer(cid, profile(cid))
            if block["type"] == "tool_use":
                history.extend(tool_history(block))
            elif kind == 0:
                history.extend([dict(role="assistant", content=[block]), initial("b" * 64, 0)])
                followup = request_body(task + "/" + "b" * 64 + ".0.0.1", model, history)
                check_input(json.loads(followup))
                lengths.append(len(followup))
    return sizes


async def read_turn(content, row):
    cid = row["cid"]
    spec = profile(cid)
    wanted = answer(cid, spec)
    expected = ["message_start", "content_block_start"] + ["content_block_delta"] * provider.count(spec)
    expected += ["content_block_stop", "message_delta", "message_stop"]
    pieces = []
    async for event, obj in stream_load.events(content):
        if event == "ping":
            continue
        if event == "error" and "stop" not in row:
            row["outcome"] = "sse_error"
            return
        idx = row["events"]
        if idx >= len(expected) or event != expected[idx]:
            raise ValueError("Bad event order")
        row["events"] += 1
        if event.startswith("content_block") and obj["index"] != 0:
            raise ValueError("Bad block index")
        if event == "message_start":
            msg = obj["message"]
            if (msg["id"], msg["model"], msg["role"], msg["type"]) != (
                "msg_" + cid,
                row["model"],
                "assistant",
                "message",
            ):
                raise ValueError("Wrong response")
        elif event == "content_block_start":
            block = obj["content_block"]
            if block != (dict(wanted, input={}) if spec["tool"] else dict(type="text", text="")):
                raise ValueError("Bad content block")
        elif event == "content_block_delta":
            delta = obj["delta"]
            field = "partial_json" if spec["tool"] else "text"
            if delta["type"] != ("input_json_delta" if spec["tool"] else "text_delta") or not delta[field]:
                raise ValueError("Bad incremental data")
            now = CLOCK()
            row.setdefault("first", now)
            row["gap"] = max(row["gap"], now - row.get("last", now))
            row["last"] = now
            pieces.append(delta[field])
            if row.get("interrupt"):
                # Only the explicit control closes after the first delta of the final response.
                row["outcome"] = "interrupted"
                return
        elif event == "message_delta":
            if obj["delta"]["stop_reason"] != ("tool_use" if spec["tool"] else "end_turn"):
                raise ValueError("Bad stop reason")
        elif event == "message_stop":
            row["stop"] = CLOCK()
    if "stop" not in row:
        return
    text = "".join(pieces)
    block["input" if spec["tool"] else "text"] = json.loads(text) if spec["tool"] else text
    if block != wanted:
        raise ValueError("Wrong generated content")
    row["outcome"] = "complete"
    return block


def rounds(task, kind, speed):
    if kind is None:
        return [task]
    return [f"{task}.{kind}.{i}.{speed}" for i in range(len(TASKS[kind]["rounds"]))]


async def generate(client, base, keys, job):
    speed = job.get("speed", 1)
    origins = job.get("direct", {}).get(job["model"])
    if origins and any(not url.startswith("http://127.0.0.1:") for url, _ in origins):
        raise ValueError("Expected loopback origins")
    rows, active, previous = [], set(), {}
    limit = job["inFlight"]

    async def execute(task, kind, due, session, context, calls, user, pos):
        if kind is None:
            target = origins[pos % len(origins)] if origins else (base, keys[user])
            await stream_load.call(client, target, calls[0])
            return
        history = []
        deadline = due + SPEC["taskDeadline"] / speed
        try:
            async with asyncio.timeout_at(deadline):
                if context:
                    prior, waiter = context
                    prior_result = await asyncio.shield(waiter)
                    if not prior_result:
                        return
                    block, finished = prior_result
                    history = [initial(prior, 0), dict(role="assistant", content=[block])]
                    calls[0]["sessionWait"] = max(0, finished - due)
                history.append(initial(task, kind))
                ready = due
                for step, row in enumerate(calls):
                    cid = row["cid"]
                    spec = profile(cid)
                    data = request_body(cid, job["model"], history)
                    row.update(start=CLOCK(), planned=ready, events=0, gap=0, outcome="incomplete")
                    target = origins[(pos + step) % len(origins)] if origins else (base, keys[user])
                    block = await stream_load.request(client, target, row, data, read_turn, session)
                    if block is None:
                        return
                    if not spec["tool"]:
                        return block, row["end"]
                    history.extend(tool_history(block))
                    row["toolWait"] = timing(cid, "tool").uniform(0.2, 2) / speed
                    ready = row["end"] + row["toolWait"]
                    await asyncio.sleep(max(0, ready - CLOCK()))
        except TimeoutError:
            for row in calls:
                if row["outcome"] == "incomplete":
                    row["outcome"] = "client_timeout"

    async with asyncio.TaskGroup() as group:
        for task, due, kind, parent, pos in schedule(job):
            remaining = due - CLOCK()
            if remaining > 0:
                await asyncio.sleep(remaining)
            # Overdue positions still pass the original lateness and capacity checks.
            # Do not yield once per release when several are already due.
            context = previous.pop(parent) if parent is not None else None
            session = context[0] if context else task
            key = session + "/" + task if context else task
            calls = [
                dict(
                    cid=cid,
                    task=task,
                    session=session,
                    kind=kind,
                    due=due,
                    planned=due,
                    model=job["model"],
                    outcome="blocked",
                )
                for cid in rounds(key, kind, speed)
            ]
            if due == job.get("interruptAt"):
                calls[-1]["interrupt"] = True
            rows.extend(calls)
            delay = CLOCK() - due
            refusal = stream_load.refusal(delay, len(active), limit)
            if refusal:
                calls[0].update(outcome=refusal, end=CLOCK())
                future = asyncio.get_running_loop().create_future()
                future.set_result(None)
            else:
                user = job["index"] % len(keys)
                future = group.create_task(execute(task, kind, due, session, context, calls, user, pos))
                active.add(future)
                future.add_done_callback(active.discard)
            if kind == 0 and not context:
                previous[pos] = task, future
    return rows
