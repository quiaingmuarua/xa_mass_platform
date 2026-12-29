"""Dedicated, explicitly authorized member journey through the installed HTTPS ingress."""
from datetime import datetime
import json
from pathlib import Path
import re
import uuid

from .business import api
from .common import Problem, atomic, canonical, digest, need, secret, wait_for
from .verify import history, pending


GROUPS = "llm/consumption/groups"


def one(rows, field, value):
    matches = [row for row in rows if row[field] == value]
    need(len(matches) == 1, "MEMBER_DRIFT", "Check the dedicated account and group identity.")
    return matches[0]


def inspect_member(svc, selection, *, prepared=False, legacy=False):
    uid = selection["userId"]
    users = api(svc, "users")
    found = [u for u in users if u["userId"] == uid]
    if not found:
        need(not prepared and selection.get("createMember") is True, "ACCEPTANCE_MEMBER",
             "Prepare the configured disabled, direct chat member or authorize creation in the input.")
        user = None
    else:
        user = one(found, "userId", uid)
        need(user["role"] == ("llm-member" if legacy else "member") and user["projectIds"] == ["chat"]
             and not user.get("allProjects") and not user["workerGroupIds"] and not user.get("workerProvider")
             and not user.get("loginProviders"), "MEMBER_SCOPE", "Use a dedicated chat member without other grants.")
    policy = api(svc, GROUPS)
    group = one(policy["groups"], "id", selection["group"])
    grant = group["channels"].get(selection["channel"])
    need(group["enabled"] and not group.get("chargeCredits", False) and grant
         and all(grant["scope"] == "all" or r["model"] in grant["models"] for r in selection["requests"]),
         "ACCEPTANCE_GRANTS", "Review the approved models in the dedicated observation-only group.")
    member = next((m for m in policy["members"] if m["id"] == uid), None)
    need(not member or not member.get("agentId"), "MEMBER_SCOPE", "Do not use an agent's customer for acceptance.")
    if not prepared:
        need(not user or not user["hasAccessKey"] and not user.get("enabled", False),
             "MEMBER_BUSY", "The dedicated member must start disabled without an existing login.")
        need(not member or not member.get("groupId") and not member["keys"],
             "MEMBER_BUSY", "A pre-existing membership or personal key cannot be replaced.")
    return user, policy, member, digest(canonical([group, policy["definitionRevision"]]))


def assign(svc, uid, group, policy):
    request = dict(revision=policy["revision"], definitionRevision=policy["definitionRevision"],
                   userId=uid, groupId=group)
    review = api(svc, GROUPS + "/review", request)
    need(not set(review["users"]) - {uid} and not review["keys"] and not review.get("boundKeys")
         and not review.get("priceKeys") and not review.get("reconfigureKeys"), "MEMBER_IMPACT",
         "Refusing to alter existing keys or other memberships.")
    api(svc, GROUPS, dict(**request, confirmation=review["confirmation"]))


def verify_row(line, request, selection, state, activated_at):
    row = line["call"]
    since = int(datetime.fromisoformat(activated_at.replace("Z", "+00:00")).timestamp() * 1000)
    need(row["userId"] == selection["userId"] and row["consumptionKeyId"] == state["keyId"]
         and row["entrypoint"] == request["entrypoint"] and row["model"] == request["model"]
         and row["requestedApiProvider"] == row["actualApiProvider"] == selection["channel"]
         and row["upstreamRequestModel"] == state["upstream"][request["model"]]
         and row["appliedDefinitionRevision"] == state["definitionRevision"]
         and row["provider"] and row["workerId"] and row["upstreamModel"]
         and since <= row["startedAt"] <= row["finishedAt"] and row["outcome"] == "completed"
         and row["gatewayStatus"] == row["upstreamStatus"] == 200 and row["writeFailed"] is False
         and all(row[k] is True for k in ("submitted", "receiptVerified", "terminalWritten"))
         and (row["streaming"] is True if request["entrypoint"] == "playground" else True)
         and (not row["streaming"] or row["nativeStop"] is True)
         and all(type(row["tokens"].get(k)) is int and row["tokens"][k] >= 0 for k in ("input","output"))
         and line["debitStatus"] == "observation_only" and not float(line.get("debitedUsd") or "0"),
         "CALL_MISMATCH", "Reconcile the recorded delivery, model, channel and wallet. Do not replay.")
    return str(uuid.UUID(line["callId"]))


def call(svc, selection, state, request, activated_at, save, login, personal):
    entry = request["entrypoint"]
    calls = state["calls"]
    if entry not in calls:
        # Durable intent is a one-way boundary, including a crash before reading headers.
        calls[entry] = dict(status="sent_or_unknown")
        save()
        native = entry == "native"
        auth = {"Authorization": "Bearer " + (personal if native else login)}
        if not native:
            auth.update({"X-XA-Expected-Channel": selection["channel"], "X-XA-Consumption-Key-Id": state["keyId"]})
        response = {}
        try:
            code, body = svc.request("/api/v1/llm/" + ("v1/messages" if native else "playground/messages"),
                                     headers=auth, response_headers=response, timeout=90,
                                     observation=dict(model=request["model"], stream=not native, max_tokens=32,
                                                      messages=[dict(role="user", content="Reply OK.")]))
            if response.get("message"):
                calls[entry]["messageId"] = response["message"]
                save()
            need(code == 200 and (json.loads(body).get("content") if native else "message_stop" in body),
                 "CALL_RESPONSE", "Check the original response and Usage. Never resend this request.",
                 actual={"entrypoint": entry, "httpStatus": code})
        except (OSError, ValueError, TimeoutError):
            # A lost response is reconciled with the original Key, never retried.
            pass
    intent = calls[entry]
    if intent["status"] == "verified":
        return intent["callId"]
    mid = intent.get("messageId")
    selector = "messageId=" + mid if mid else "user=" + selection["userId"] + "&key=" + state["keyId"]
    def read():
        result = api(svc, "llm/usage/history?scope=global&limit=10&" + selector)
        matches = [line for line in result["rows"] if line["call"]["entrypoint"] == entry]
        need(not result.get("nextCursor") and len(matches) <= 1, "CALL_AMBIGUOUS",
             "Reconcile the original attempt under the dedicated key. Never replay.")
        return matches
    matches = []
    def committed():
        matches[:] = read()
        return bool(matches)
    if not wait_for(committed, 8):
        pending("No unique committed receipt for " + entry + ". Reconcile the original call, do not resend.",
                actual={"keyId": state["keyId"], "entrypoint": entry})
    line = matches[0]
    message = line["call"]["messageId"]
    need(message and (not mid or message == mid), "CALL_MISMATCH", "Check the original message identity.")
    call_id = verify_row(line, request, selection, state, activated_at)
    intent.update(status="verified", messageId=message, callId=call_id, receiptSha256=digest(canonical(line)))
    save()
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

    def check(self):
        return inspect_member(self.svc, self.selection, prepared=True)

    def prepare(self):
        svc, s, uid = self.svc, self.state, self.uid
        if "initial" not in s:
            user, _, _, grant = inspect_member(svc, self.selection)
            self.mark(initial="disabled" if user else "absent", grant=grant, cleanup="required")
        user, _, _, grant = self.check() if s["initial"] != "absent" else inspect_member(
            svc, self.selection, prepared=bool(s.get("created")))
        if user is None:
            api(svc, "users", dict(userId=uid, role="member", displayName=self.label, projectIds=["chat"]))
            self.mark(created=True)
        if s["initial"] == "absent":
            user = one(api(svc, "users"), "userId", uid)
            need(user["displayName"] == self.label, "MEMBER_DRIFT", "Reconcile creation of the dedicated account.")
            self.mark(created=True)
        need(grant == s["grant"], "MEMBER_DRIFT", "The authorized group changed before acceptance.")
        self.root.mkdir(mode=0o700, exist_ok=True)
        need(not self.root.is_symlink() and self.root.stat().st_uid == 0 and not self.root.stat().st_mode & 0o077,
             "PRIVATE_INPUT", "Inspect the private acceptance directory.")
        login_file = self.root / "login"
        if not login_file.exists():
            need(not user["enabled"] and not user["hasAccessKey"] and not s.get("loginIntent"),
                 "LOGIN_UNCERTAIN", "Reconcile the dedicated account login before proceeding. Never replace a live key.")
            self.mark(loginIntent=True)
            login = api(svc, "users/" + uid + "/access-key", {})["accessKey"]
            atomic(login_file, login.encode())
        login = secret(login_file)
        me = api(svc, "me", token=login)
        need(me["userId"] == uid and set(me["role"]["permissions"]) == {"chat.use"}
             and me["projectIds"] == ["chat"], "MEMBER_SCOPE", "Verify the restricted member login.")
        _, policy, member, grant = self.check()
        need(member and grant == s["grant"] and member["groupId"] in ("", self.selection["group"])
             and (not member["groupId"] or s.get("groupIntent")), "MEMBER_DRIFT", "Reconcile the original member.")
        if not member["groupId"]:
            self.mark(groupIntent=True)
            assign(svc, uid, self.selection["group"], policy)
        channel = self.selection["channel"]
        access = api(svc, "llm/consumption", token=login)
        models = {r["model"] for r in self.selection["requests"]}
        choices = access["channels"][channel]["models"]
        need(access["enabled"] and models <= choices.keys(), "MODEL_AUTHORIZATION", "Check the requested models.")
        definitions = api(svc, "llm/supply/definitions")
        provider = definitions["apiProviders"][channel]
        self.mark(upstream={m: provider["modelMapping"][m] for m in models},
                  definitionRevision=provider["definitionRevision"])
        key_file = self.root / "personal"
        if not key_file.exists():
            need(not s.get("keyIntent") and not api(svc, "llm/keys", token=login),
                 "KEY_UNCERTAIN", "Reconcile the original temporary personal Key before continuing.")
            self.mark(keyIntent=True)
            result = api(svc, "llm/keys", dict(name=self.label, authorization=access["authorization"],
                         assignments={choices[m]: channel for m in models}), token=login)
            atomic(key_file, result["token"].encode())
            self.mark(keyId=result["key"]["keyId"])
        personal = secret(key_file)
        key = one(api(svc, "llm/keys", token=login), "name", self.label)
        need(key["keyId"] == s.get("keyId", key["keyId"]) and key["revision"] == 1,
             "KEY_DRIFT", "Check the temporary Key identity before proceeding.")
        self.mark(keyId=key["keyId"])
        found = api(svc, "llm/v1/models", token=personal)["data"]
        need(models <= {row["id"] for row in found}, "MODEL_DISCOVERY", "Verify discovery using the dedicated key.")
        return login, personal

    def cleanup(self):
        s, uid, svc = self.state, self.uid, self.svc
        if s.get("cleanup") in (None, "done"):
            return
        self.mark(cleanup="pending")
        user, policy, member, _ = self.check()
        login_path, key_path = self.root / "login", self.root / "personal"
        login = secret(login_path) if login_path.exists() else None
        if user["enabled"]:
            need(s.get("loginIntent") and login and api(svc, "me", token=login)["userId"] == uid,
                 "CLEANUP_LOGIN", "Check the dedicated login. Do not replace credentials.")
            keys = api(svc, "llm/keys", token=login)
            if keys:
                need(s.get("keyIntent") and len(keys) == 1 and keys[0]["name"] == self.label
                     and keys[0]["keyId"] == s.get("keyId", keys[0]["keyId"]) and keys[0]["revision"] == 1,
                     "CLEANUP_KEY", "Reconcile unexpected keys without revoking unrelated credentials.")
                api(svc, "llm/keys/" + keys[0]["keyId"] + "/revoke", dict(revision=1), token=login, expected=(204,))
            if key_path.exists():
                api(svc, "llm/v1/models", token=secret(key_path), expected=(401,))
            if keys:
                # Revocation advances the Consumption revision used by group review.
                _, policy, member, _ = self.check()
            if member and member.get("groupId"):
                need(s.get("groupIntent") and member["groupId"] == self.selection["group"],
                     "CLEANUP_GROUP", "Reconcile unexpected membership without removing it.")
                assign(svc, uid, "", policy)
            api(svc, "users/" + uid + "/enabled", {"enabled": False})
        if login:
            api(svc, "me", token=login, expected=(401,))
        user, _, member, _ = self.check()
        need(not user["enabled"] and not user["hasAccessKey"]
             and (not member or not member.get("groupId") and not member["keys"]),
             "CLEANUP_VERIFY", "Inspect remaining temporary grants before opening traffic.")
        login_path.unlink(missing_ok=True)
        key_path.unlink(missing_ok=True)
        if self.root.exists():
            self.root.rmdir()
        self.mark(cleanup="done")

    def run(self, read, fleet):
        s, op = self.state, self.op
        if s.get("cleanup") == "pending":
            self.cleanup()
        if s.get("cleanup") == "done":
            need("verified" in s, "ACCEPTANCE_STOPPED",
                 "Reconcile this operation's original calls. Credentials were cleaned. Do not replay.")
            return s["verified"]
        try:
            login, personal = self.prepare()
            ids = [call(self.svc, self.selection, s, r, op["activatedAt"], self.save, login, personal)
                   for r in self.selection["requests"]]
            proof = dict(callIds=ids, historySha256=history(read, ids), inventory=fleet,
                         journeySha256=digest(canonical(s["calls"])), llmChecks=self.svc.cfg.checks)
            self.mark(verified=proof)
        except Exception:
            # Durable, uncertain calls must be queried first. A crashed client can
            # re-enter with the same private files and the same call intents.
            if not any(c["status"] == "sent_or_unknown" for c in s["calls"].values()):
                self.cleanup()
            raise
        self.cleanup()
        return proof
