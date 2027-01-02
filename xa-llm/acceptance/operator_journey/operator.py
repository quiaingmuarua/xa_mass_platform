"""One operator, delegated enrollment and real member-owned keys."""

from collections import Counter
from contextlib import ExitStack
import time

from archives import require
from .agent_task import exercise as browser_agent
from .client import BASE, DEFS, GROUPS, SUPPLY, ManagementClient, SupplyChanges
from .consumer import Consumer, native_id
from .customers import onboard
from .environment import ENDPOINT, FLASH, PRO, REASON, HOST
from .evidence import fingerprint, reconcile, require_browser, verify_recovery


class Journey:
    def __init__(self, stack, report, ui, api, run, witness, gate, sim, markers):
        self.stack, self.report, self.ui = stack, report, ui
        self.run, self.gate, self.sim, self.witness = run, gate, sim, witness
        self.prompt = markers["prompt"]
        # All browsers, SDKs and management checks share one ingress address. Pace
        # scripted admin traffic at half that address’s rate. Never replay a request.
        self.admin = ManagementClient(gate, api.key,
                                      requests_per_second=gate.config.admin_requests_per_second / 2)
        self.changes = SupplyChanges(self.admin.request)
        self.root = api.key
        self.denials = 0
        self.effort = report.data["effort"] = {}
        self.operations = report.data["operator"] = {}
        self.capacity = self.operations["subscriptionCapacity"] = []

    def as_user(self, user, secret):
        self.witness.add_credentials({user: secret})
        login = ManagementClient(self.gate, secret)
        require(login.request("/api/v1/me")["userId"] == user, "Mixed login")
        return login

    @staticmethod
    def selection(login):
        access = login.request(BASE + "/consumption")
        routes = {}
        for channel, scope in access["channels"].items():
            for maker in set(scope["models"].values()):
                require(maker not in routes, "The journey requires explicit choice for ambiguous channels")
                routes[maker] = channel
        return dict(authorization=access["authorization"], assignments=routes)

    @staticmethod
    def saved(user):
        return next(k for k in user.login.request(BASE + "/keys") if k["keyId"] == user.key)

    def select(self, user):
        key = self.saved(user)
        selection = self.selection(user.login)
        if selection["assignments"] != key["assignments"]:
            user.login.request(BASE + "/keys/" + user.key + "/configure",
                               dict(name=key["name"], revision=key["revision"], **selection))

    def issue(self, user, login, name):
        response = login.request(BASE + "/keys", dict(name=name, **self.selection(login)))
        self.witness.add_credentials({name: response["token"]})
        return Consumer(self, user, login, response["token"], response["key"]["keyId"])

    def roster(self):
        workers = self.run.workers("chat-workers", limit=100)
        pairs = {w["workerId"]: w["workerProperties"]["llm.providerId"] for w in workers}
        require(len(workers) == len(pairs), "Repeated worker")
        return pairs

    def ready(self, expected):
        active = {}

        def ok():
            providers = self.admin.request(SUPPLY)["providers"]
            if set(providers) != set(expected) or any(
                p["installedWorkers"] != expected[k]
                or p["enabled"] != bool(expected[k])
                or p["activeExecutions"]
                for k, p in providers.items()
            ):
                return False
            roster = self.roster()
            if not roster:
                return False
            states = self.run.observe("/worker-groups/chat-workers/workers:scheduling-observe", list(roster))
            active.clear()
            active.update({w: c for w, c in roster.items() if states.get(w) == "hot-score-overdue"})
            return Counter(active.values()) == Counter(expected)

        self.run.wait_for(ok, 90, "Installed and due")
        print("Ready", len(active), flush=True)
        return active

    def empty(self):
        a = self.admin.request
        require(
            len(a("/api/v1/users")) == 1 and not a(GROUPS)["groups"] and not a(BASE + "/keys"), "Seeded users"
        )
        defs = a(DEFS)
        require(
            not any(defs[k] for k in ("modelProviders", "actualModels", "apiProviders")), "Seeded definitions"
        )
        supply = a(SUPPLY)
        require(not supply["providers"] and not supply["apiProviders"] and not self.roster(), "Seeded supply")
        require(not a("/api/v1/projects/chat/tasks")["tasks"] and not self.sim.control()["recent"], "Prewarmed")
        require(self.gate.request("localhost", "GET", "/api/v1/me")[0] == 401, "Anonymous access")
        self.page = self.ui.login(self.root, True)
        require(
            not a("/api/v1/projects/chat/tasks")["tasks"] and not self.sim.control()["recent"],
            "Login submitted work",
        )

    def first_supply(self):
        self.ui.supply(self.page, self.sim)
        supply = self.admin.request(SUPPLY)
        (self.b,) = supply["providers"]
        self.local = supply["providers"][self.b]["apiProvider"]
        self.subscription = supply["apiProviders"][self.local]["definitionId"]
        self.primary = {self.b: "pro-b"}
        self.ready({self.b: 4})
        self.page.locator(".providers .host-section").screenshot(
            path=self.report.out / "screenshots" / "managed-supply.png",
            mask=[self.page.locator("input[type=password],.delivery")],
            mask_color="#dce1ec",
        )
        (verification,) = self.sim.control()["recent"]
        require(
            verification["account"] == "pro-b"
            and verification["charged"] == 1
            and verification["model"] == "fake-flash"
            and verification["result"] == "completed",
            "Verification",
        )
        self.report.calls.append(
            dict(upstream=fingerprint(verification["id"]), account="pro-b", charged=1, result="verify")
        )

    def authorize(self):
        self.buyer, manager, alice, token, sponsor, personal = self.ui.authorize(self.page)
        self.witness.add_credentials({"adminPersonal": personal})
        (key,) = self.admin.request(BASE + "/keys")
        require(key["assignments"] == {"fiction": self.subscription}, "Unexpected administrator grants")
        self.self_key = key
        self.me = Consumer(self, self.admin.request("/api/v1/me")["userId"], self.admin, personal, key["keyId"])
        self.sponsor = self.as_user("agentx", sponsor)
        self.manager = self.as_user("manager", manager)
        self.alice_key, self.alice_token = alice, token
        owner = self.as_user("alice", alice)
        self.witness.add_credentials({"firstPersonal": token})
        (key,) = owner.request(BASE + "/keys")
        ManagementClient(self.gate, token).request(BASE + "/keys", expected=401)
        self.alice = Consumer(self, "alice", owner, token, key["keyId"])
        role = owner.request("/api/v1/me")
        require(
            role["role"]["permissions"] == ["chat.use"]
            and role["projectIds"] == ["chat"]
            and not role["workerProvider"],
            "Unexpected enrollment",
        )
        (group,) = self.admin.request(GROUPS)["groups"]
        self.developer = group["id"]
        require(
            group["name"] == "Developer" and set(group["channels"]) == {self.subscription}
            and key["assignments"] == {"fiction": self.subscription},
            "Initial grants",
        )
        self.alice.models(FLASH, PRO)
        enrollment = "/api/v1/projects/chat/enrollments/"
        self.effort["membershipAndGroupSaves"] = self.ui.writes.count(GROUPS) + self.ui.writes.count(enrollment + "claim")
        require_browser(
            self.admin.writes + self.manager.writes + owner.writes + self.sponsor.writes,
            self.effort["membershipAndGroupSaves"],
        )
        for step in ("request", "confirm", "claim"):
            require(self.ui.writes.count(enrollment + step) == 1, "Missing or duplicate browser " + step)
        roster = self.sponsor.request(BASE + "/customers")["rows"]
        require([row["userId"] for row in roster] == ["alice"] and roster[0]["usage"]["completed"] == 0,
                "Expected exactly the newly activated customer with no orders")
        require(len(self.sim.control()["recent"]) == 1, "Unexpected submission")

    def order(self, user):
        mid, stream = self.ui.order(user, self.prompt)
        self.alice.success(mid, native_id(stream), FLASH, self.subscription, self.primary)
        if not hasattr(self, "first"):
            self.effort["firstOrderBrowserWrites"] = len(self.ui.writes)
            self.effort["bootstrap"] = (
                "Seed admin, empty model library, TLS, private stores, TARGET and quota file"
            )
            self.first = mid

            def projected():
                result = self.sponsor.request(BASE + "/customers")
                records = result["rows"]
                require(len(records) == 1 and records[0]["userId"] == "alice", "Wrong agent roster")
                self.operations["firstAgentTotals"] = dict(
                    completed=records[0]["usage"]["completed"], freshness=result["freshness"]["status"])
                return records[0]["usage"]["completed"] == 1

            # The immutable per-call receipt precedes the asynchronous user-day projection.
            self.run.wait_for(projected, 10, "Agent's first daily total")
            visible = self.sponsor.request(BASE + "/customers/history?user=alice")["rows"]
            require(len(visible) == 1 and visible[0]["outcome"] == "completed" and visible[0]["model"] == FLASH,
                    "Agent first order differs from the browser and supplier")
            user.locator(".usage-detail").screenshot(
                path=self.report.out / "screenshots" / "personal-usage.png",
                mask=[user.locator(".usage-detail .identifier dd").first],
                mask_color="#dce1ec",
            )

            with self.me.stream(FLASH, self.subscription, self.primary) as first:
                self.self_message = first
            self.ui.check_delivery(self.page, FLASH, self.subscription, self.me.key, first)
            self.operations["selfServiceDelivery"] = True

    def change(self, **values):
        draft, impact = self.changes.review(**values)
        require("changes" in impact and "users" in impact, "Missing change preview")
        self.changes.apply(draft, impact)

    def assign(self, user, group):
        self.change(userId=user, groupId=group)
        members = self.admin.request(GROUPS)["members"]
        current = next(m for m in members if m["id"] == user)
        require((current["groupId"] or "") == group, "Membership mismatch")

    def group(self, name, title, routes, enabled=True):
        prev = next((g for g in self.admin.request(GROUPS)["groups"] if g["id"] == name), {})
        self.change(
            group=dict(
                id=name,
                name=title,
                revision=prev.get("revision", 0),
                recommended=False,
                description="",
                enabled=enabled,
                channels={route["channel"]: dict(scope="selected", models=route["models"]) for route in routes.values()},
                defaults={},
            )
        )

    def consumers(self):
        a = self.admin.request
        owner = self.alice.login
        self.other = self.issue("alice", owner, "Alice second")
        self.retired = self.issue("alice", owner, "Before restart")
        owner.request(BASE + "/keys/" + self.retired.key + "/revoke", dict(revision=1), expected=204)
        self.retired.deny(status=401)
        owner.request(BASE + "/keys/" + self.other.key + "/configure", dict(revision=1, name="Alice alt"))
        self.other.models(FLASH, PRO)
        before = self.sim.control()["stats"]
        owner.request(BASE + "/members", dict(userId="denied", displayName="Denied"), expected=403)
        self.manager.request(GROUPS + "/review", dict(userId="alice", groupId=""), expected=403)
        for login in (owner, self.manager):
            for path in (SUPPLY, BASE + "/usage?scope=global", "/api/v1/users", "/api/v1/roles"):
                login.request(path, expected=403)
        owner.request(BASE + "/v1/models", expected=403)
        self.changes.define("model-providers", "reason", displayName="Reason Labs")
        self.changes.define("models", REASON, modelProvider="reason")
        self.alice.deny(REASON)
        self.guest = self.as_user("guest", self.manager.member("guest"))
        self.guest.request(BASE + "/keys", dict(name="denied"), expected=403)
        require(not self.guest.request(BASE + "/consumption")["channels"], "Unassigned consumer")
        self.guest.request(BASE + "/usage")
        self.manager.request(BASE + "/usage")
        self.bob_key = self.manager.member("bob1")
        self.bob_login = self.as_user("bob1", self.bob_key)
        require(not self.bob_login.usage(self.first), "Another user's call exposed")
        a(
            "/api/v1/roles",
            dict(id="observer", label="Observer", permissions=["chat.use", "runtime.view"], home="/llm/"),
            expected=201,
        )
        a(
            "/api/v1/users",
            dict(
                userId="viewer",
                displayName="Viewer",
                role="observer",
                projectIds=["chat"],
                workerProvider=False,
            ),
        )
        self.viewer = self.as_user("viewer", a("/api/v1/users/viewer/access-key", method="POST")["accessKey"])
        self.viewer.request(SUPPLY, expected=403)
        self.viewer.request(SUPPLY + "/instances", {}, expected=403)
        self.manager.request(SUPPLY + "/instances", {}, expected=403)
        owner.request(
            SUPPLY + "/cooldowns/observe", dict(hostKey=HOST, providerId=self.b, builtIn=True), expected=403
        )
        a(
            "/api/v1/users/viewer",
            dict(displayName="Runtime observer", role="observer", projectIds=["chat"], workerProvider=False),
            method="PUT",
        )
        self.viewer.request(BASE + "/usage?scope=global", expected=403)
        require("protection" not in self.viewer.cooldown(HOST, self.b), "Private quota exposed")
        require(self.sim.control()["stats"] == before, "Denied operation reached supplier")
        key = self.subscription
        session = "journey-first"
        reply, initial = self.alice.send(FLASH, key, self.primary, session=session)
        history = [
            dict(role="user", content=self.prompt),
            dict(role="assistant", content=reply.content),
            dict(role="user", content="follow-up"),
        ]
        _, repeat = self.alice.send(FLASH, key, self.primary, session=session, messages=history)
        require(initial["selection"] == "initial" and repeat["selection"] == "reused", "Session lost")
        with self.other.stream(PRO, key, self.primary):
            pass
        self.sim.control("behavior", account="pro-b", tool=True)
        tool = [dict(name="fake_lookup", input_schema={"type": "object"})]
        start, _ = self.alice.send(FLASH, key, self.primary, tools=tool)
        block = start.content[0]
        require(start.stop_reason == "tool_use" and block.input == {"query": "example"}, "Tool not requested")
        end, _ = self.alice.send(
            FLASH,
            key,
            self.primary,
            tools=tool,
            messages=[
                dict(role="user", content=self.prompt),
                dict(role="assistant", content=start.content),
                dict(role="user", content=[dict(type="tool_result", tool_use_id=block.id, content="done")]),
            ],
        )
        require(end.stop_reason == "end_turn", "Tool did not finish")
        self.sim.control("behavior", account="pro-b", tool=False)
        # The delegated task above still creates only direct members. A separate platform
        # administration flow adds a customer with no consumption permission or prior calls.
        self.agent = self.as_user("agenta", onboard(self.ui, self.gate, self.witness, self.root))
        self.manager.request(BASE + "/agents", expected=403)
        self.manager.request(BASE + "/members", dict(userId="denya", displayName="Denied", agentId="agenta"), expected=403)
        self.agent.request(BASE + "/customers/history?user=alice", expected=404)
        self.operations["agentCustomerScope"] = True

    def manage(self, provider, action, **data):
        self.changes.edit(f"/instances/{provider}/{action}", draining=action == "disable", **data)

    def channel(self, name, model, account):
        route = dict(addressMode="fixed", authentication="bearer", endpoint=ENDPOINT,
                     modelMapping={model: model.replace("lab-", "fake-")})
        protocols = {"anthropic_messages": route}
        if name == "economy":
            protocols["openai_responses"] = dict(route, endpoint=ENDPOINT.removesuffix("messages")+"responses")
        info = self.changes.define("channels", name, displayName=name.title(), protocols=protocols)
        self.changes.edit(
            "/channels/reference",
            id=name,
            definitionId=name,
            definitionRevision=info["apiProviders"][name]["definitionRevision"],
        )
        self.changes.edit("/instances", id=account, apiProvider=name, maxParallel=2,
                          modelsByProtocol={p:[model] for p in protocols}, apiKey="sk-fake-" + account)
        self.manage(account, "enable")

    def expand(self):
        existing = self.ready({self.b: 4})
        before = self.admin.request(SUPPLY)
        start = len(self.ui.writes)
        self.sim.deliver.clear()
        try:
            with self.alice.stream(FLASH, self.subscription, self.primary):
                self.ui.second_account(self.page)
                after = self.admin.request(SUPPLY)
                active = after["providers"][self.b]
                require(active["enabled"] and active["installedWorkers"] == 4 and active["activeExecutions"] == 1
                        and before["apiProviders"] == after["apiProviders"]
                        and after["providers"]["pro-a"]["apiProvider"] == self.local,
                        "First account interrupted or channel replaced during expansion")
                self.sim.deliver.set()
        finally:
            self.sim.deliver.set()
        changes = [path for path in self.ui.writes[start:] if path.startswith(SUPPLY + "/")]
        require(changes == [SUPPLY + "/instances", SUPPLY + "/instances/pro-a/enable"],
                "Unexpected second account operations")
        self.effort["secondAccountWrites"] = len(changes)
        expanded = self.ready({self.b: 4, "pro-a": 8})
        require(existing.items() <= expanded.items(), "First account lost Worker identities")
        self.operations["secondAccountDuringStream"] = True
        self.primary["pro-a"] = "pro-a"
        self.channel("economy", FLASH, "free")
        self.channel("wallet", REASON, "balance")
        self.fleet = {self.b: 4, "pro-a": 8, "free": 2, "balance": 2}
        self.ready(self.fleet)
        definitions = self.admin.request(DEFS)
        users = {u["userId"] for u in self.admin.request("/api/v1/users")}
        require(users == {self.admin.request("/api/v1/me")["userId"], "manager", "alice", "bob1", "guest", "viewer",
                          "agenta", "eric", "agentx"}, "Missing account or partial enrollment")
        self.operations.update(
            workers=sum(self.fleet.values()),
            channels=len(definitions["apiProviders"]),
            instances=len(self.fleet),
            users=len(users),
            makers=len(definitions["modelProviders"]),
            models=len(definitions["actualModels"]),
        )
        require(
            [self.operations[k] for k in ("workers", "channels", "instances", "users", "makers", "models")]
            == [16, 3, 4, 9, 2, 3],
            "Directory drift",
        )
        sub = dict(channel=self.subscription, models=[FLASH, PRO])
        self.basic = dict(fiction=dict(channel="economy", models=[FLASH]))
        self.group("basic", "Basic", self.basic)
        self.group("flash", "Flash Only", dict(fiction=dict(channel=self.subscription, models=[FLASH])))
        self.group(
            self.developer, "Developer", dict(fiction=sub, reason=dict(channel="wallet", models=[REASON]))
        )
        start = len(self.ui.writes)
        self.ui.extend(self.page, REASON, self.me.key)
        (extended,) = self.admin.request(BASE + "/keys")
        require([p for p in self.ui.writes[start:] if p.startswith(BASE + "/keys")] ==
                [BASE + "/keys/" + self.me.key + "/configure"], "Reissued or repeated a personal key write")
        require(all(extended.get(k) == self.self_key.get(k) for k in (
            "keyId", "createdAt", "name", "secretRevision", "secretResetAt", "expiresAt",
            "dailyLimitPoints", "totalLimitPoints", "maxConcurrency"))
            and extended["revision"] == self.self_key["revision"] + 1
            and extended["assignments"] == {"fiction": self.subscription, "reason": "wallet"},
            "Unexpected change to existing key or terms")
        # Keep using the SDK built with the original secret on both routes.
        self.me.models(FLASH, PRO, REASON)
        self.me.send(FLASH, self.subscription, self.primary)
        self.me.send(REASON, "wallet", {"balance": "balance"})
        require(len(self.admin.usage(self.self_message)) == 1, "First order disappeared")
        self.operations["extendedOriginalKey"] = True
        self.assign("bob1", "basic")
        require(len(self.admin.request(GROUPS)["groups"]) == 3, "Missing groups")
        page, token = self.ui.issue_from_guide(self.bob_key, FLASH)
        self.witness.add_credentials({"Bob": token})
        key, = self.bob_login.request(BASE + "/keys")
        require(key["assignments"] == {"fiction": "economy"}, "Guide issued a different target")
        self.bob = Consumer(self, "bob1", self.bob_login, token, key["keyId"])
        self.bob.models(FLASH)
        self.bob.deny(PRO)
        browser_agent(self, page)
        for group, models, channel, accounts in [
            ("flash", (FLASH,), self.subscription, self.primary),
            ("basic", (FLASH,), "economy", {"free": "free"}),
            (self.developer, (FLASH, PRO, REASON), self.subscription, self.primary),
        ]:
            self.assign("alice", group)
            for user in (self.alice, self.other):
                self.select(user)
                user.models(*models)
                if PRO not in models:
                    user.deny(PRO)
                user.send(FLASH, channel, accounts)
            self.bob.send(FLASH, "economy", {"free": "free"})
        self.alice.send(REASON, "wallet", {"balance": "balance"})
        self.manage("balance", "disable")
        self.ready({**self.fleet, "balance": 0})
        self.manage("balance", "configure", apiKey="sk-fake-max")
        self.manage("balance", "configure", maxParallel=3)
        self.manage("balance", "enable")
        self.ready({**self.fleet, "balance": 3})
        self.alice.send(REASON, "wallet", {"balance": "max"})
        self.manage("balance", "disable")
        self.ready({**self.fleet, "balance": 0})
        self.manage("balance", "configure", apiKey="sk-fake-balance")
        self.manage("balance", "configure", maxParallel=2)
        self.manage("balance", "enable")
        self.identities = self.ready(self.fleet)
        self.alice.send(REASON, "wallet", {"balance": "balance"})

    def quotas(self):
        sim = self.sim
        for name in ("pro-a", "pro-b"):
            sim.control("behavior", account=name, firstMs=15, intervalMs=225, chunks=32)
        require("protection" not in self.viewer.cooldown(HOST, "pro-a"), "Observer saw budget")

        remaining = {8: 100, 4: 20, 2: 5, 0: 0}

        def wait(keep):
            def applied():
                row = self.admin.cooldown(HOST, "pro-a")
                policy = row.get("protection") or {}
                return (
                    row["matched"] == 8
                    and row["complete"]
                    and row["cooling"] == 8 - keep
                    and policy.get("queryStatus") == "ok"
                    and policy["targetCapacity"] == keep
                    and (keep == 8 or policy["reason"] == "5h")
                    and any(
                        w["id"] == "5h" and w["remaining"] == remaining[keep]
                        for w in policy["quota"]["windows"]
                    )
                )

            self.run.wait_for(applied, 28, "Quota and actual cooldown")

        def occupy(n):
            wait(n)
            with ExitStack() as held:
                for _ in range(n + 4):
                    held.enter_context(self.alice.stream(FLASH, self.subscription, self.primary))
                counts = self.admin.request(SUPPLY)["providers"]
                require(
                    counts["pro-a"]["activeExecutions"] == n
                    and counts[self.b]["activeExecutions"] == 4
                    and sim.control()["stats"]["active"] == n + 4,
                    "Incomplete concurrent occupation",
                )
                self.capacity.append(n + 4)
                before = len(self.report.calls)
                if n == 2:
                    sim.window("5h", 0)
                    wait(0)
                    require(
                        self.admin.request(SUPPLY)["providers"]["pro-a"]["activeExecutions"] == 2,
                        "Interrupted in-flight request",
                    )
            cohort = self.report.calls[before:]
            require(
                len({c["worker"] for c in cohort}) == n + 4
                and Counter(c["account"] for c in cohort) == Counter({"pro-a": n, "pro-b": 4}),
                "Wrong capacity",
            )
            print("Occupied", n, 4, flush=True)

        # Earlier shared calls may have consumed either account.
        sim.window("5h", 100)
        occupy(8)
        sim.window("5h", 20)
        occupy(4)
        sim.window("5h", 5)
        occupy(2)
        occupy(0)
        self.bob.send(FLASH, "economy", {"free": "free"})
        self.alice.send(REASON, "wallet", {"balance": "balance"})
        sim.control("advance", hours=5)
        occupy(8)
        # Block all Subscription capacity while Economy could serve the identical model.
        until = int(time.time() * 1000) + 90000
        self.admin.hold(HOST, "pro-a", until)
        sim.window("5h", 0)
        wait(0)
        self.admin.hold(HOST, self.b, until)
        self.alice.unbound()
        self.admin.hold(HOST, self.b, None)
        sim.window("5h", 100)

        def manual():
            view = self.admin.cooldown(HOST, "pro-a")
            return view["protection"]["targetCapacity"] == 8 and view["earliest"] == view["latest"] == until

        self.run.wait_for(manual, 16, "Manual priority")
        self.admin.hold(HOST, "pro-a", None)
        wait(8)
        require(self.ready(self.fleet) == self.identities, "Worker replacement during protection")
        for name in ("pro-a", "pro-b"):
            sim.control("behavior", account=name, firstMs=35, intervalMs=20, chunks=10)

    def disable(self, provider):
        self.manage(provider, "disable")
        self.ready({**self.fleet, provider: 0})

    def faults(self):
        incident = self.admin.writes
        self.disable("pro-a")
        self.manage(self.b, "configure", apiKey="sk-fake-invalid")
        self.ready({**self.fleet, "pro-a": 0})
        self.alice.fault("unauthorized", 401, 0, self.subscription, self.b)
        self.manage(self.b, "configure", apiKey="sk-fake-pro-b")
        self.ready({**self.fleet, "pro-a": 0})
        for fault, status, debit in [
            ("rate_limit", 429, 0),
            ("before_error", 503, 0),
            ("after_error", 503, 1),
            ("stream_drop", 200, 1),
        ]:
            self.alice.fault(fault, status, debit, self.subscription, self.b)
        self.alice.send(FLASH, self.subscription, {self.b: "pro-b"})
        self.manage("pro-a", "enable")
        self.ready(self.fleet)
        self.effort["faultIsolationAndRepairWrites"] = self.admin.writes - incident

    def persisted(self, *, restarted=False):
        def durable_keys(login):
            keys = login.request(BASE + "/keys")
            for key in keys:
                meter = key["spend"]
                require(meter["available"] and meter["activeCalls"] == 0, "Missing or busy personal Key meter")
                last = meter.pop("lastUsedAt", None)
                require(not restarted or last is None, "Restored a prior process's Key admission time")
            return keys

        a = self.admin.request
        supply = a(SUPPLY)
        return dict(
            users=a("/api/v1/users"),
            roles=a("/api/v1/roles"),
            groups=a(GROUPS),
            activatedCustomers=self.sponsor.request(BASE + "/customers?view=directory")["rows"],
            agentCustomers=self.agent.request(BASE + "/customers")["rows"],
            definitions=a(DEFS),
            channels=supply["apiProviders"],
            revision=supply["revision"],
            installed={
                name: {
                    k: item[k]
                    for k in ("credentialConfigured", "enabled", "models", "maxParallel", "apiProvider")
                }
                for name, item in supply["providers"].items()
            },
            keys=durable_keys(self.alice.login),
            bobKeys=durable_keys(self.bob_login),
        )

    def restart(self):
        # Keep the alternate channel stopped deliberately. No bootstrap, credential or membership writes.
        self.disable("free")
        stable = {**self.fleet, "free": 0}
        identities = self.ready(stable)
        before = self.persisted()
        writes = self.admin.writes
        for context in list(self.ui.browser.contexts):
            context.close()
        old = self.run.process
        self.run.restart()
        require(old.poll() is not None and old.pid != self.run.process.pid, "Restart skipped")
        require(self.ready(stable) == identities, "Restart changed active identities")
        verify_recovery(before, self.persisted(restarted=True), self.admin.writes - writes)
        require(not self.alice.login.usage(self.first), "Unexpected retained instance history")
        self.viewer.request(SUPPLY, expected=403)
        require("protection" not in self.viewer.cooldown(HOST, "pro-a"), "Restored role leak")
        self.retired.deny(status=401)
        self.buyer = self.ui.login(self.alice_key)
        self.alice.models(FLASH, PRO, REASON)
        self.alice.send(REASON, "wallet", {"balance": "balance"})
        self.ui.reopen(self.buyer, self.alice.key, FLASH, self.alice_token)
        self.order(self.buyer)
        self.manage("free", "enable")
        require(self.ready(self.fleet) == self.identities, "Recovered identity mismatch")
        self.bob.send(FLASH, "economy", {"free": "free"})
        self.operations["restartPreserved"] = True
        self.effort["runtimeRestarts"] = 1

    def retire(self):
        self.alice.login.request(BASE + "/keys/" + self.other.key + "/revoke", dict(revision=self.saved(self.other)["revision"]), expected=204)
        self.other.deny(status=401)
        self.alice.send(FLASH, self.subscription, self.primary)
        self.assign("bob1", "")
        self.bob.deny()
        self.assign("bob1", "basic")
        self.bob.deny()
        self.select(self.bob)
        self.bob.send(FLASH, "economy", {"free": "free"})
        self.group("basic", "Basic", self.basic, False)
        self.bob.deny()
        self.group("basic", "Basic", self.basic)
        self.bob.send(FLASH, "economy", {"free": "free"})
        self.admin.request("/api/v1/users/bob1/enabled", {"enabled": False})
        self.bob_login.request("/api/v1/me", expected=401)
        self.bob.deny(status=401)
        restored = self.admin.request("/api/v1/users/bob1/access-key", method="POST")["accessKey"]
        self.bob_login = self.as_user("bob1", restored)
        self.bob.login = self.bob_login
        self.bob.send(FLASH, "economy", {"free": "free"})
        self.admin.request("/api/v1/users/bob1/enabled", {"enabled": False})
        self.bob.deny(status=401)
        self.disable("free")
        self.alice.send(FLASH, self.subscription, self.primary)
        self.manage("free", "enable")
        self.ready(self.fleet)
        self.alice.send(PRO, self.subscription, self.primary)

    def reconcile(self):
        calls = self.report.calls
        self.report.data["supplier"] = reconcile(calls, self.sim.control())
        require(self.capacity == [12, 8, 6, 4, 12], "Missing occupancy")
        self.report.data["consumer"] = dict(
            completed=sum(c["result"] == "completed" for c in calls),
            faults=sum(c["result"] not in {"completed", "verify"} for c in calls),
            deniedMessages=self.denials,
            missingReceipts=0,
            crossChannel=0,
        )
        require(self.report.data["consumer"]["faults"] == 5, "Missing failures")
