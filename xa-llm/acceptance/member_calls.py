"""XA LLM member operations shared by the installed client and CI. No fixtures or retries."""


def send(read, entry, model, *, channel, login, personal, key_id, stream, max_tokens, prompt):
    body = dict(
        model=model, stream=stream, max_tokens=max_tokens, messages=[dict(role="user", content=prompt)]
    )
    if entry == "native":
        return read("/v1/messages", body, key=personal, stream=stream)
    if entry != "playground" or not channel or not key_id or not stream:
        raise ValueError("Expected a streaming Playground call on the selected Key and channel")
    return read(
        "/playground/messages",
        body,
        key=login,
        stream=True,
        extra={"X-XA-Expected-Channel": channel, "X-XA-Consumption-Key-Id": key_id},
    )


def verify_delivery(row, *, mid, user, key, model, channel):
    if not mid or row["messageId"] != mid or row["userId"] != user or row["consumptionKeyId"] != key:
        raise ValueError("Wrong caller")
    if (
        row["model"] != model
        or not channel
        or row["requestedApiProvider"] != channel
        or row["actualApiProvider"] != channel
    ):
        raise ValueError("Wrong model or route")
    if (
        row["outcome"] != "completed"
        or row["upstreamStatus"] != 200
        or row["gatewayStatus"] != 200
        or any(row[k] is not True for k in ("submitted", "receiptVerified", "terminalWritten"))
        or row["writeFailed"] is not False
    ):
        raise ValueError("Unverified delivery")
