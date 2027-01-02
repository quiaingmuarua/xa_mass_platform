"""Dedicated, explicitly authorized member journey through the installed HTTPS ingress."""

from datetime import datetime, timezone
from decimal import Decimal
import http.client
import json
from pathlib import Path
import re
import uuid

from deployment.common import api, pending, Problem, atomic, canonical, digest, need, secret, wait_for
from member_calls import send, verify_delivery
from verify_upgrade import verify_execution
from xa_llm_probe import history


GROUPS = "llm/consumption/groups"
FAILED_CALL = (
    "Reconcile the original failure first. Never replay. After cleanup and separate approval, "
    "use --accept-calls JSON_ID SSE_ID for two already committed calls. See DEPLOY.md Recover."
)


def can_confirm(state):
    calls = list(state.get("calls", {}).values())
    return (
        state.get("cleanup") == "done"
        and not state.get("verified")
        and any(c["status"] == "failed" and 400 <= c.get("httpStatus", 0) < 600 for c in calls)
        and all(c["status"] in ("failed", "verified") for c in calls)
    )


def one(rows, field, value):
    matches = [row for row in rows if row[field] == value]
    need(len(matches) == 1, "MEMBER_DRIFT", "Check the dedicated account and group identity.")
    return matches[0]


def inspect_member(svc, selection, *, prepared=False, cleanup=False):
    uid = selection["userId"]
    users = api(svc, "users")
    found = [u for u in users if u["userId"] == uid]
    if not found:
        need(
            (not prepared or cleanup) and selection.get("createMember") is True,
            "ACCEPTANCE_MEMBER",
            "Prepare the configured disabled, direct chat member or authorize creation in the input.",
        )
        user = None
    else:
        user = one(found, "userId", uid)
        need(
            user["role"] == "member"
            and user["projectIds"] == ["chat"]
            and not user.get("allProjects")
            and not user["workerGroupIds"]
            and not user.get("workerProvider")
            and not user.get("loginProviders"),
            "MEMBER_SCOPE",
            "Use a dedicated chat member without other grants.",
        )
    policy = api(svc, GROUPS)
    member = next((m for m in policy["members"] if m["id"] == uid), None)
    need(
        not member or not member.get("agentId"),
        "MEMBER_SCOPE",
        "Do not use an agent's customer for acceptance.",
    )
    # A disabled or edited group must not prevent removal of our own credentials.
    if cleanup:
        return user, policy, member, None
    group = one(policy["groups"], "id", selection["group"])
    grant = group["channels"].get(selection["channel"])
    need(
        group["enabled"]
        and not group.get("chargeCredits", False)
        and grant
        and all(grant["scope"] == "all" or r["model"] in grant["models"] for r in selection["requests"]),
        "ACCEPTANCE_GRANTS",
        "Review the approved models in the dedicated observation-only group.",
    )
    if not prepared:
        need(
            not user or not user["hasAccessKey"] and not user.get("enabled", False),
            "MEMBER_BUSY",
            "The dedicated member must start disabled without an existing login.",
        )
        need(
            not member or not member.get("groupId") and not member["keys"],
            "MEMBER_BUSY",
            "A pre-existing membership or personal key cannot be replaced.",
        )
    return user, policy, member, digest(canonical([group, policy["definitionRevision"]]))


def assign(svc, uid, group, policy):
    request = dict(
        revision=policy["revision"],
        definitionRevision=policy["definitionRevision"],
        userId=uid,
        groupId=group,
    )
    review = api(svc, GROUPS + "/review", request)
    need(
        not set(review["users"]) - {uid}
        and not review["keys"]
        and not review.get("boundKeys")
        and not review.get("priceKeys")
        and not review.get("reconfigureKeys"),
        "MEMBER_IMPACT",
        "Refusing to alter existing keys or other memberships.",
    )
    api(svc, GROUPS, dict(**request, confirmation=review["confirmation"]))


def verify_row(line, request, selection, state, activated_at, *, mid=None):
    row = line["call"]
    since = int(datetime.fromisoformat(activated_at.replace("Z", "+00:00")).timestamp() * 1000)
    model = request["model"]
    try:
        verify_delivery(
            row,
            mid=mid or row["messageId"],
            user=selection["userId"],
            key=state["keyId"],
            model=model,
            channel=selection["channel"],
        )
        verify_execution(
            row,
            streaming=request["format"] == "sse",
            maker=state["makers"][model],
            channel=selection["channel"],
            upstream=state["upstream"][model],
            since=since,
        )
    except (KeyError, TypeError, ValueError) as error:
        raise Problem("CALL_MISMATCH", "Reconcile the original execution receipt. Never resend.") from error
    need(
        row["appliedDefinitionRevision"] == state["definitionRevision"]
        and line["debitStatus"] == "observation_only"
        and Decimal(line.get("debitedPoints") or "0") == 0,
        "CALL_MISMATCH",
        "Reconcile the recorded definition, delivery and wallet. Do not replay.",
    )
    return str(uuid.UUID(line["callId"]))


def call(svc, selection, state, request, activated_at, save, authorization, personal, *, received=None):
    entry = request["format"]
    calls = state["calls"]
    delivered = False
    if entry not in calls:
        # Durable intent is a one-way boundary, including a crash before reading headers.
        calls[entry] = dict(status="sent_or_unknown")
        save()
        streaming = entry == "sse"
        response = {}

        def read(path, body, *, key, stream, extra=None):
            return svc.request(
                "/api/v1/llm" + path,
                headers={"Authorization": "Bearer " + key, **(extra or {})},
                response_headers=response,
                timeout=90,
                observation=body,
            )

        try:
            code, body = send(
                read,
                request["model"],
                channel=selection["channel"],
                authorization=authorization,
                personal=personal,
                key_id=state["keyId"],
                stream=streaming,
                max_tokens=32,
                prompt="Reply OK.",
            )
            if response.get("message") and re.fullmatch(r"[a-zA-Z0-9_.:-]{1,128}", response["message"]):
                calls[entry]["messageId"] = response["message"]
                save()
            if code != 200 or not ("message_stop" in body if streaming else json.loads(body).get("content")):
                calls[entry].update(status="failed", httpStatus=code)
                save()
                raise Problem(
                    "CALL_RESPONSE",
                    (
                        FAILED_CALL
                        if 400 <= code < 600
                        else "Check the original response and Usage. Never resend."
                    ),
                    actual={"format": entry, "httpStatus": code},
                )
            delivered = bool(calls[entry].get("messageId"))
        except (OSError, ValueError, http.client.HTTPException):
            # A lost response is reconciled with the original Key, never retried.
            pass
    intent = calls[entry]
    if intent["status"] == "verified":
        return intent["callId"]
    need(
        intent["status"] == "sent_or_unknown",
        "CALL_RESPONSE",
        "Reconcile the failed call before any new authorization. Do not replay.",
    )
    mid = intent.get("messageId")
    selector = "messageId=" + mid if mid else "user=" + selection["userId"] + "&key=" + state["keyId"]

    def read():
        result = api(svc, "llm/usage/history?scope=global&limit=10&" + selector)
        matches = [line for line in result["rows"] if line["call"]["entrypoint"] == "native"
                   and line["call"].get("streaming") is (entry == "sse")]
        need(
            not result.get("nextCursor") and len(matches) <= 1,
            "CALL_AMBIGUOUS",
            "Reconcile the original attempt under the dedicated key. Never replay.",
        )
        return matches

    matches = []

    def committed():
        matches[:] = read()
        return bool(matches)

    if not wait_for(committed, 8):
        pending(
            "No unique committed receipt for " + entry + ". Reconcile the original call, do not resend.",
            actual={"keyId": state["keyId"], "format": entry},
        )
    line = matches[0]
    message = line["call"]["messageId"]
    need(
        message and re.fullmatch(r"[a-zA-Z0-9_.:-]{1,128}", message) and (not mid or message == mid),
        "CALL_MISMATCH",
        "Check the original message identity.",
    )
    try:
        call_id = verify_row(line, request, selection, state, activated_at, mid=mid)
    except Problem:
        intent.update(status="failed", messageId=message)
        save()
        raise
    intent.update(
        status="verified",
        messageId=message,
        callId=call_id,
        receiptSha256=digest(canonical(line)),
        evidence="live_and_committed" if delivered else "reconciled_committed",
    )
    save()
    if received is not None:
        received[call_id] = line
    return call_id


class MemberJourney:
    def __init__(self, svc, op, save):
        self.svc, self.op, self.save = svc, op, save
        self.selection = op["inputs"]["acceptance"]
        self.uid = self.selection["userId"]
        self.state = op.setdefault("memberJourney", dict(calls={}))
        self.label = "deploy-" + op["operationId"][:16]
        self.root = Path("/run") / ("xa-mass-member-" + op["operationId"])

    def mark(self, **fields):
        self.state.update(fields)
        self.save()

    def check(self, *, cleanup=False):
        user, policy, member, grant = inspect_member(self.svc, self.selection, prepared=True, cleanup=cleanup)
        if self.state.get("initial") == "absent" and user:
            need(
                user["displayName"] == self.label,
                "MEMBER_DRIFT",
                "Reconcile creation of the dedicated account.",
            )
        return user, policy, member, grant

    def prepare(self):
        svc, s, uid = self.svc, self.state, self.uid
        if "initial" not in s:
            user, _, _, grant = inspect_member(svc, self.selection)
            need(
                self.op.get("memberGrant", grant) == grant,
                "MEMBER_DRIFT",
                "Review changes to the dedicated group and channel since preflight.",
            )
            self.mark(initial="disabled" if user else "absent", grant=grant, cleanup="required")
        elif s["initial"] == "absent" and not s.get("created"):
            user, _, _, grant = inspect_member(svc, self.selection)
        else:
            user, _, _, grant = self.check()
        if user is None:
            api(svc, "users", dict(userId=uid, role="member", displayName=self.label, projectIds=["chat"]))
            user, _, _, grant = self.check()
        if s["initial"] == "absent" and not s.get("created"):
            need(
                user["displayName"] == self.label,
                "MEMBER_DRIFT",
                "Reconcile creation of the dedicated account.",
            )
            self.mark(created=True)
        need(grant == s["grant"], "MEMBER_DRIFT", "The authorized group changed before acceptance.")
        self.root.mkdir(mode=0o700, exist_ok=True)
        need(
            not self.root.is_symlink()
            and self.root.stat().st_uid == 0
            and not self.root.stat().st_mode & 0o077,
            "PRIVATE_INPUT",
            "Inspect the private acceptance directory.",
        )
        login_file = self.root / "login"
        if not login_file.exists():
            need(
                not user["enabled"] and not user["hasAccessKey"] and not s.get("loginIntent"),
                "LOGIN_UNCERTAIN",
                "Reconcile the dedicated account login before proceeding. Never replace a live key.",
            )
            self.mark(loginIntent=True)
            login = api(svc, "users/" + uid + "/access-key", {})["accessKey"]
            atomic(login_file, login.encode())
        login = secret(login_file)
        me = api(svc, "me", token=login)
        need(
            me["userId"] == uid
            and set(me["role"]["permissions"]) == {"chat.use"}
            and me["projectIds"] == ["chat"],
            "MEMBER_SCOPE",
            "Verify the restricted member login.",
        )
        _, policy, member, grant = self.check()
        need(
            member
            and grant == s["grant"]
            and member["groupId"] in ("", self.selection["group"])
            and (not member["groupId"] or s.get("groupIntent")),
            "MEMBER_DRIFT",
            "Reconcile the original member.",
        )
        if not member["groupId"]:
            self.mark(groupIntent=True)
            assign(svc, uid, self.selection["group"], policy)
        channel = self.selection["channel"]
        access = api(svc, "llm/consumption", token=login)
        models = {r["model"] for r in self.selection["requests"]}
        choices = access["channels"][channel]["models"]
        need(
            access["enabled"] and models <= choices.keys(),
            "MODEL_AUTHORIZATION",
            "Check the requested models.",
        )
        definitions = api(svc, "llm/supply/definitions")
        provider = definitions["apiProviders"][channel]
        messages = provider["protocols"].get("anthropic_messages", {}).get("modelMapping", {})
        need(models <= messages.keys(), "MESSAGES_MAPPING", "Select a channel offering Messages for every requested model.")
        upstream = {m: messages[m] for m in models}
        revision = provider["definitionRevision"]
        if "upstream" in s:
            need(
                s["upstream"] == upstream and s["definitionRevision"] == revision,
                "MODEL_DRIFT",
                "Reconcile changes to the authorized channel before continuing.",
            )
        else:
            self.mark(upstream=upstream, makers={m: choices[m] for m in models}, definitionRevision=revision)
        key_file = self.root / "personal"
        if not key_file.exists():
            need(
                not s.get("keyIntent") and not api(svc, "llm/keys", token=login),
                "KEY_UNCERTAIN",
                "Reconcile the original temporary personal Key before continuing.",
            )
            self.mark(keyIntent=True)
            result = api(
                svc,
                "llm/keys",
                dict(
                    name=self.label,
                    authorization=access["authorization"],
                    assignments={choices[m]: channel for m in models},
                ),
                token=login,
            )
            atomic(key_file, result["token"].encode())
            self.mark(keyId=result["key"]["keyId"])
        personal = secret(key_file)
        key = one(api(svc, "llm/keys", token=login), "name", self.label)
        need(
            key["keyId"] == s.get("keyId", key["keyId"]) and key["revision"] == 1,
            "KEY_DRIFT",
            "Check the temporary Key identity before proceeding.",
        )
        self.mark(keyId=key["keyId"])
        found = api(svc, "llm/v1/models", token=personal)["data"]
        need(
            models <= {row["id"] for row in found},
            "MODEL_DISCOVERY",
            "Verify discovery using the dedicated key.",
        )
        return access["authorization"], personal

    def cleanup(self):
        s, uid, svc = self.state, self.uid, self.svc
        if s.get("cleanup") in (None, "done"):
            return
        self.mark(cleanup="pending", remaining=["temporary_key", "group", "login"])
        user, policy, member, _ = self.check(cleanup=True)
        login_path, key_path = self.root / "login", self.root / "personal"
        login = secret(login_path) if login_path.exists() else None
        if user and user["enabled"]:
            need(
                s.get("loginIntent") and login and api(svc, "me", token=login)["userId"] == uid,
                "CLEANUP_LOGIN",
                "Check the dedicated login. Do not replace credentials.",
            )
            keys = api(svc, "llm/keys", token=login)
            if keys:
                need(
                    s.get("keyIntent")
                    and len(keys) == 1
                    and keys[0]["name"] == self.label
                    and keys[0]["keyId"] == s.get("keyId", keys[0]["keyId"])
                    and keys[0]["revision"] == 1,
                    "CLEANUP_KEY",
                    "Reconcile unexpected keys without revoking unrelated credentials.",
                )
                api(
                    svc,
                    "llm/keys/" + keys[0]["keyId"] + "/revoke",
                    dict(revision=1),
                    token=login,
                    expected=(204,),
                )
            if key_path.exists():
                api(svc, "llm/v1/models", token=secret(key_path), expected=(401,))
            self.mark(remaining=["group", "login"])
            if keys:
                # Revocation advances the Consumption revision used by group review.
                _, policy, member, _ = self.check(cleanup=True)
            if member and member.get("groupId"):
                need(
                    s.get("groupIntent") and member["groupId"] == self.selection["group"],
                    "CLEANUP_GROUP",
                    "Reconcile unexpected membership without removing it.",
                )
                assign(svc, uid, "", policy)
            self.mark(remaining=["login"])
            api(svc, "users/" + uid + "/enabled", {"enabled": False})
        if login:
            api(svc, "me", token=login, expected=(401,))
        user, _, member, _ = self.check(cleanup=True)
        need(
            (not user and not s.get("created") or user and not user["enabled"] and not user["hasAccessKey"])
            and (not member or not member.get("groupId") and not member["keys"]),
            "CLEANUP_VERIFY",
            "Inspect remaining temporary grants before opening traffic.",
        )
        login_path.unlink(missing_ok=True)
        key_path.unlink(missing_ok=True)
        if self.root.exists():
            self.root.rmdir()
        self.mark(
            cleanup="done",
            remaining=[],
            cleanedAt=datetime.now(timezone.utc).isoformat(timespec="milliseconds"),
        )

    def confirm_existing(self, read, fleet, messages):
        """Read separately authorized evidence after a failed HTTP delivery. Never issue credentials or calls."""
        s = self.state
        need(
            can_confirm(s) and len(set(messages)) == len(messages) == 2,
            "INPUT_CONFLICT",
            "Only a cleaned HTTP failure accepts two explicit Message IDs.",
        )
        user, _, _, grant = inspect_member(self.svc, self.selection)
        need(user and grant == s["grant"], "MEMBER_DRIFT", "Restore the approved member and group first.")
        ids, received = [], {}
        key = None
        for request, mid in zip(self.selection["requests"], messages):
            page = read("/llm/usage/history?scope=global&messageId=" + mid)
            need(
                len(page["rows"]) == 1 and not page.get("nextCursor"),
                "CALL_AMBIGUOUS",
                "Check the two committed Message IDs. Do not issue new requests.",
            )
            line = page["rows"][0]
            key = key or line["call"]["consumptionKeyId"]
            need(
                key and key != s["keyId"] and line["groupId"] == self.selection["group"],
                "CALL_MISMATCH",
                "Use the same dedicated member, group and one separately authorized Key.",
            )
            cid = verify_row(line, request, self.selection, dict(s, keyId=key), s["cleanedAt"], mid=mid)
            ids.append(cid)
            received[cid] = line
        proof = dict(
            callIds=ids,
            historySha256=history(read, ids, received),
            inventory=fleet,
            journeySha256=digest(canonical(messages)),
            llmChecks=self.svc.cfg.checks,
            confirmedMessages=messages,
        )
        self.mark(verified=proof)
        return proof

    def run(self, read, fleet):
        s, op = self.state, self.op
        if s.get("cleanup") == "pending" or s.get("verified"):
            self.cleanup()
        if s.get("verified"):
            proof = s["verified"]
            need(
                proof["inventory"] == fleet and history(read, proof["callIds"]) == proof["historySha256"],
                "RECEIPT_DRIFT",
                "Reconcile the original historical calls. Never reopen the member.",
            )
            return proof
        if s.get("cleanup") == "done":
            need(
                not s["calls"],
                "ACCEPTANCE_STOPPED",
                FAILED_CALL if can_confirm(s) else "Reconcile the mismatched receipt. Do not replay.",
            )
            # No model request was attempted and the original disabled state was proved.
            s.clear()
            self.mark(calls={})
        try:
            ids = []
            received = {}
            credentials = None
            for r in self.selection["requests"]:
                # Resolve existing intents first, even when /run was lost in a reboot.
                if r["format"] not in s["calls"] and credentials is None:
                    credentials = self.prepare()
                ids.append(
                    call(
                        self.svc,
                        self.selection,
                        s,
                        r,
                        op["activatedAt"],
                        self.save,
                        *(credentials or (None, None)),
                        received=received,
                    )
                )
            proof = dict(
                callIds=ids,
                historySha256=history(read, ids, received),
                inventory=fleet,
                journeySha256=digest(canonical(s["calls"])),
                llmChecks=self.svc.cfg.checks,
            )
            self.mark(verified=proof)
        except Exception:
            # Durable, uncertain calls must be queried first. A crashed client can
            # re-enter with the same private files and the same call intents.
            states = {c["status"] for c in s["calls"].values()}
            if not states or "failed" in states:
                self.cleanup()
            raise
        self.cleanup()
        return proof
