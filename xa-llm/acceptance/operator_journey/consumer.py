"""Independent official clients. Join two different message IDs only at the consumer."""

from contextlib import contextmanager
import json

from anthropic import APIStatusError, APIError
from archives import require
from sdk_evidence import client, verify_unbound
from .environment import FLASH, HOST
from .evidence import fingerprint, verify_success, verify_denial


def native_id(stream):
    events = [json.loads(line[5:]) for line in stream.splitlines() if line.startswith("data:")]
    require(
        events[0]["type"] == "message_start"
        and events[-1]["type"] == "message_stop"
        and any(e["type"] == "content_block_delta" for e in events),
        "Incomplete Playground stream",
    )
    return events[0]["message"]["id"]


class Consumer:
    def __init__(self, lab, user, login, token, key):
        self.lab, self.user, self.login, self.key = lab, user, login, key
        self.sdk = lab.stack.enter_context(client(lab.run.url, token))

    def models(self, *expected):
        require({m.id for m in self.sdk.models.list()} == set(expected), "Unexpected model grant")

    def params(self, model, session=None, messages=None):
        return dict(
            model=model,
            max_tokens=64,
            extra_headers={"x-xa-session-id": session} if session else {},
            messages=messages or [dict(role="user", content=self.lab.prompt)],
        )

    def rows(self, mid):
        self.lab.run.wait_for(lambda: self.login.usage(mid), 5, "Personal Usage")
        (mine,) = self.login.usage(mid)
        (admin,) = self.lab.admin.usage(mid, global_scope=True)
        return admin, mine

    def success(self, mid, native, model, channel, accounts):
        lab = self.lab
        row, mine = self.rows(mid)
        worker = row["workerId"]
        provider = lab.roster()[worker]
        require(row["provider"] == HOST + "/" + provider and provider in accounts, "Unexpected instance")
        event = next(e for e in lab.sim.control()["recent"] if e["id"] == native)
        verify_success(
            row,
            mine,
            event,
            mid=mid,
            native=native,
            user=self.user,
            key=self.key,
            model=model,
            channel=channel,
            account=accounts[provider],
            worker=worker,
            runtime_view=self.login is lab.admin,
        )
        lab.report.calls.append(
            dict(
                message=fingerprint(mid),
                upstream=fingerprint(native),
                user=self.user,
                key=fingerprint(self.key),
                model=model,
                channel=channel,
                worker=fingerprint(worker),
                instance=provider,
                receipt=row["receiptVerified"],
                terminal=row["terminalWritten"],
                account=accounts[provider],
                charged=event["charged"],
                result="completed",
            )
        )
        return row

    def send(self, model, channel, accounts, *, session=None, messages=None, tools=None):
        args = self.params(model, session, messages)
        if tools:
            args["tools"] = tools
        raw = self.sdk.messages.with_raw_response.create(**args)
        body = raw.parse()
        require(body.content and body.stop_reason in ("end_turn", "tool_use"), "Missing native result")
        row = self.success(raw.headers["x-xa-message-id"], body.id, model, channel, accounts)
        return body, row

    @contextmanager
    def stream(self, model, channel, accounts, session=None):
        with self.sdk.messages.create(stream=True, **self.params(model, session)) as s:
            mid = s.response.headers["x-xa-message-id"]
            events = iter(s)
            start = next(events)
            require(
                start.type == "message_start" and any(e.type == "content_block_delta" for e in events),
                "No stream",
            )
            yield mid
            require(list(events)[-1].type == "message_stop", "Missing terminal")
            self.success(mid, start.message.id, model, channel, accounts)

    def deny(self, model=FLASH, status=403):
        before = self.lab.sim.control()["stats"]
        try:
            self.sdk.messages.create(**self.params(model))
        except APIStatusError as error:
            verify_denial(
                error.status_code,
                status,
                error.response.headers.get("x-xa-message-id"),
                before,
                self.lab.sim.control()["stats"],
            )
        else:
            raise AssertionError("Unauthorized request succeeded")
        self.lab.denials += 1

    def unbound(self):
        before = self.lab.sim.control()["stats"]
        try:
            self.sdk.messages.create(**self.params(FLASH))
        except APIStatusError as error:
            verify_unbound(self.lab.run, self.login.usage, error)
        else:
            raise AssertionError("Unexpected cross-channel fallback")
        require(self.lab.sim.control()["stats"] == before, "Unavailable channel was bypassed")
        self.lab.operations["noFallback"] = True

    def fault(self, code, status, debit, channel, instance):
        sim = self.lab.sim
        before = sim.control()
        if code != "unauthorized":
            sim.control("behavior", account="pro-b", fault=code)
        if code == "stream_drop":
            with self.sdk.messages.create(**self.params(FLASH), stream=True) as s:
                mid = s.response.headers["x-xa-message-id"]
                kinds = []
                try:
                    for event in s:
                        kinds.append(event.type)
                except APIError:
                    pass
                require(
                    "content_block_delta" in kinds and "message_stop" not in kinds, "Bad stream interruption"
                )
        else:
            try:
                self.sdk.messages.create(**self.params(FLASH))
            except APIStatusError as e:
                require(e.status_code == status, "Unexpected upstream status")
                mid = e.response.headers["x-xa-message-id"]
            else:
                raise AssertionError("Fault returned success")
        row, mine = self.rows(mid)
        require(
            row["provider"] == HOST + "/" + instance
            and row["actualApiProvider"] == channel
            and row["consumptionKeyId"] == self.key
            and row["submitted"]
            and row["workerId"]
            and row["outcome"]
            == mine["outcome"]
            == ("execution_error" if code == "stream_drop" else "upstream_error")
            and row["upstreamStatus"] == status
            and self.lab.roster()[row["workerId"]] == instance
            and row["userId"] == mine["userId"] == self.user
            and row["consumptionKeyId"] == mine["consumptionKeyId"]
            and not row["terminalWritten"],
            "Fault attribution",
        )
        after = sim.control()
        event = after["recent"][0]
        require(
            len(after["recent"]) == len(before["recent"]) + 1
            and event["result"] == code
            and event["charged"] == debit
            and event["account"] == ("invalid" if code == "unauthorized" else "pro-b")
            and after["stats"]["executed"] - before["stats"]["executed"] == debit,
            "Unexpected fault debit",
        )
        self.lab.report.calls.append(
            dict(
                message=fingerprint(mid),
                upstream=fingerprint(event["id"]),
                account=event["account"],
                charged=debit,
                result=code,
                user=self.user,
                key=fingerprint(self.key),
                model=FLASH,
                terminal=row["terminalWritten"],
                upstreamStatus=status,
                worker=fingerprint(row["workerId"]),
                instance=instance,
                channel=channel,
                receipt=row["receiptVerified"],
                outcome=row["outcome"],
            )
        )
