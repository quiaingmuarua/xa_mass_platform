"""Evidence collection for the official SDK. No XA-specific wire parser or retry."""
import hashlib
import time
import anthropic

from archives import require


def client(base, key):
    return anthropic.Anthropic(base_url=base + "/api/v1/llm", auth_token=key, max_retries=0, timeout=75)


def verified_worker(http, base, personal):
    """Join the authorized business receipt to platform-only execution evidence."""
    (delivery,) = http(base + "/usage?scope=global&messageId=" + personal["messageId"])["recent"]
    require(not personal.get("workerId") and not personal.get("taskId")
            and all(delivery[k] == personal[k] for k in
                    ("userId", "messageId", "consumptionKeyId", "actualApiProvider", "outcome", "receiptVerified"))
            and delivery.get("workerId"), "Missing or inconsistent platform receipt")
    return delivery["workerId"]


def verify_unbound(run, recent, failure):
    # Same verdict as RepairTask.unbound: the item TTL and binding deadline race.
    status = failure.status_code
    mid = failure.response.headers.get("x-xa-message-id")
    require(mid and status in (502, 504) and not failure.response.headers.get("x-xa-worker-id"), "Missing admission")

    def usage():
        return recent(mid)

    run.wait_for(usage, 5, "Unbound Usage")
    (row,) = usage()
    expected = ("timeout", "binding") if status == 504 else ("execution_error", "execution")
    require(
        row["messageId"] == mid and row["gatewayStatus"] == status and row["submitted"]
        and row["durationMs"] >= 5000 and row.get("workerId") is None and row["upstreamStatus"] is None
        and not row["receiptVerified"] and not row["terminalWritten"] and not row["writeFailed"]
        and (row["outcome"], row["reason"]) == expected,
        "Wrong no-supply outcome",
    )


def measure(sdk, model, messages, workers, *, failures=(), first_data=None, stop=None,
            on_headers=None, on_text=None, submitted=None, worker_key=str, max_tokens=128, observe_model=False):
    start = time.monotonic()
    row = dict(model=model, chunks=0, bytes=0, firstDataMillis=None)
    digest = hashlib.sha256()

    def elapsed():
        return round(1000 * (time.monotonic() - start))

    def response_headers(response):
        headers = response.headers
        row.update(httpStatus=response.status_code, workerId=headers.get("x-xa-worker-id"),
                   messageId=headers.get("x-xa-message-id"), responseMillis=elapsed())
        if not row["messageId"] or (row["workerId"] and worker_key(row["workerId"]) not in workers):
            raise AssertionError("Missing admission or incorrect model assignment")
        if on_headers:
            on_headers(row)

    if submitted:
        submitted.set()
    try:
        stream = sdk.messages.create(model=model, messages=messages, stream=True, max_tokens=max_tokens)
    except anthropic.APIStatusError as exc:
        if exc.status_code < 500:
            raise
        response_headers(exc.response)
        reason = "deadline" if exc.status_code == 504 else "upstream_failed" if row["workerId"] else "execution"
    else:
        reason = None
        with stream:
            response_headers(stream.response)
            started = False
            try:
                for event in stream:
                    if event.type == "message_start":
                        if started or (not observe_model and event.message.model != model) or not row["workerId"]:
                            raise AssertionError("Unexpected Messages identity")
                        row["responseModel"] = event.message.model
                        if observe_model:
                            row["inputTokens"] = event.message.usage.input_tokens
                        started = True
                    elif event.type == "content_block_delta" and event.delta.type == "text_delta":
                        if not started:
                            raise AssertionError("Text before message_start")
                        if not event.delta.text:
                            continue
                        if not row["chunks"]:
                            row["firstDataMillis"] = elapsed()
                            if first_data:
                                first_data.set()
                        chunk = event.delta.text.encode()
                        row["chunks"] += 1
                        row["bytes"] += len(chunk)
                        digest.update(chunk)
                        if on_text:
                            on_text(event.delta.text)
                        if stop and stop():
                            row.update(outcome="closed", closedMillis=elapsed())
                            break
                    elif event.type == "message_delta":
                        row["stopReason"] = event.delta.stop_reason
                        if observe_model:
                            row["outputTokens"] = event.usage.output_tokens
                    elif event.type == "message_stop":
                        if not started or not row.get("stopReason") or not row["chunks"]:
                            raise AssertionError("Incomplete Messages success")
                        row["outcome"] = "complete"
                        break
                else:
                    raise AssertionError("EOF without message_stop")
            except anthropic.APIError as exc:
                # Only an explicit in-stream API error is a terminal. Never accept transport loss.
                if isinstance(exc, anthropic.APIConnectionError) or not isinstance(exc.body, dict):
                    raise
                reason = "upstream_failed"
    if reason:
        if reason not in failures:
            raise AssertionError(f"Unexpected Messages failure: {reason} (HTTP {row['httpStatus']})")
        row.update(outcome="incomplete", reason=reason)
    row.update(elapsedMillis=elapsed(), textSha256=digest.hexdigest())
    return row
