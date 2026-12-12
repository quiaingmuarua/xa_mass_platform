"""Decode the bounded Chat stream and validate its receipt over the delivered UTF-8 bytes."""
import hashlib
import json
import re
import time
from collections.abc import Iterator

from .errors import ProtocolError
from .models import Event, Result


def check(condition, message):
    if not condition:
        raise ProtocolError(message)


def _object(pairs):
    value = dict(pairs)
    check(len(value) == len(pairs), "Duplicate JSON field")
    return value


def decode(raw):
    try:
        value = json.loads(raw, object_pairs_hook=_object)
    except (ValueError, RecursionError):
        raise ProtocolError("Invalid JSON response") from None
    check(isinstance(value, dict), "Expected a JSON object")
    return value


def frames(response) -> Iterator[Event]:
    # Comments and trace metadata share the wire budget but never the text digest.
    remaining = 256 * 1024
    kind, data = None, []
    while raw := response.readline(remaining + 1):
        remaining -= len(raw)
        check(remaining >= 0, "Chat stream exceeds the byte limit")
        try:
            line = raw.decode("utf-8").removesuffix("\n").removesuffix("\r")
        except UnicodeError:
            raise ProtocolError("Invalid UTF-8 in event stream") from None
        if not line:
            if data:
                check(kind in ("trace", "data", "complete", "error"), "Unexpected event type")
                yield Event(kind, decode("\n".join(data)))
            kind, data = None, []
        elif line.startswith("event:"):
            check(kind is None, "Duplicate event type")
            kind = line[6:].removeprefix(" ")
        elif line.startswith("data:"):
            data.append(line[5:].removeprefix(" "))
        elif not line.startswith(":"):
            check(line.startswith(("id:", "retry:")), "Invalid SSE field")
    check(not data and kind is None, "Stream ended inside an event")


def identifier(value):
    return isinstance(value, str) and bool(re.fullmatch(r"[A-Za-z0-9._:/-]{1,256}", value))


_STAGES = ("admitted", "worker_bound", "upstream_started", "upstream_response", "worker_failure")


def trace_event(value, previous):
    stage = value.get("stage")
    check(stage in _STAGES and type(value.get("atMs")) is int and value["atMs"] >= 0, "Invalid trace stage")
    if previous:
        check(_STAGES.index(stage) > _STAGES.index(previous["stage"]) and value["atMs"] >= previous["atMs"],
              "Out-of-order trace")
    expected = {"stage", "atMs"}
    if stage != "admitted":
        check(identifier(value.get("workerId")), "Invalid trace Worker")
        expected.add("workerId")
    if stage not in ("admitted", "worker_bound") and value.get("provider") is not None:
        check(identifier(value["provider"]), "Invalid Provider")
        expected.add("provider")
    if stage == "upstream_response":
        check(type(value.get("status")) is int and 100 <= value["status"] <= 599, "Invalid upstream status")
        expected.add("status")
    if stage == "worker_failure":
        check(identifier(value.get("cause")), "Invalid failure cause")
        expected.add("cause")
    check({key for key, field in value.items() if field is not None} == expected, "Unexpected trace fields")
    return {key: field for key, field in value.items() if key in expected}


def events(response, turn, start) -> Iterator[Event]:
    trace, text = [], []
    worker = provider = first = terminal = None
    size = 0
    digest = hashlib.sha256()
    for event in frames(response):
        check(terminal is None, "Event received after terminal")
        value = event.payload
        if event.type == "trace":
            frame = trace_event(value, trace[-1] if trace else None)
            if "workerId" in frame:
                check(worker is None or worker == frame["workerId"], "Conflicting Worker identity")
                worker = frame["workerId"]
            if "provider" in frame:
                check(provider is None or provider == frame["provider"], "Conflicting Provider identity")
                provider = frame["provider"]
            trace.append(frame)
            yield Event("trace", frame.copy())
        elif event.type == "data":
            data = value.get("data")
            check(type(value.get("seq")) is int and value["seq"] == len(text) + 1
                  and isinstance(data, str) and data, "Missing, empty or out-of-order text")
            if first is None:
                first = round((time.monotonic() - start) * 1000)
            try:
                chunk = data.encode("utf-8")
            except UnicodeError:
                raise ProtocolError("Invalid Unicode text") from None
            text.append(data)
            size += len(chunk)
            digest.update(chunk)
            yield Event("data", {"seq": len(text), "data": data})
        elif event.type == "complete":
            check(text and type(value.get("lastSeq")) is int and value["lastSeq"] == len(text)
                  and type(value.get("bytes")) is int and value["bytes"] == size
                  and value.get("sha256") == digest.hexdigest() and identifier(value.get("workerId"))
                  and worker in (None, value["workerId"]), "Completion receipt disagrees with text or Worker")
            worker = value["workerId"]
            terminal = Event("complete", {k: value[k] for k in ("lastSeq", "bytes", "sha256", "workerId")})
        else:
            check(identifier(value.get("reason")), "Missing or invalid error reason")
            terminal = Event("error", {"reason": value["reason"]})
    check(terminal is not None, "Stream ended without a terminal event")
    complete = terminal.type == "complete"
    turn.result = Result(turn.turn_id, turn.message_id, "complete" if complete else "incomplete",
                         terminal.payload.get("reason"), worker, provider, len(text), size,
                         digest.hexdigest() if complete else None, first,
                         round((time.monotonic() - start) * 1000), tuple(trace), "".join(text))
    yield terminal
