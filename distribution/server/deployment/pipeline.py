"""One local deploy operation. Record intent before changes and verify the effect on re-entry."""

from datetime import datetime, timezone
import os
from pathlib import Path
import re
import shutil
import time
import uuid

import xa_mass_db as db
from . import business, database
import batch_checks_upgrade
import xa_llm_member
import xa_llm_probe
from .common import (
    Problem,
    api,
    absolute,
    atomic,
    canonical,
    checksum,
    digest,
    execute,
    install,
    need,
    package,
    private,
    read_json,
    sync_dir,
    wait_for,
)
from .host import Services, ctl, directory, ready, service_state
from .verify import check_installed, verify, verify_login_providers


def now():
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def check_file(path, expected):
    return path.is_file() and not path.is_symlink() and checksum(path) == expected


def match_runner(state, release, binary):
    pid = int(state["MainPID"])
    if not pid:
        return False
    cmd = Path(f"/proc/{pid}/cmdline").read_bytes().split(b"\0")
    return os.fsencode(release / binary) in cmd


def switch(home, release):
    temporary = home / ".current.next"
    if temporary.is_symlink():
        temporary.unlink()
    temporary.symlink_to(release, target_is_directory=True)
    os.replace(temporary, home / "current")
    sync_dir(home)


def audit(cfg, op, phase):
    with cfg.audit.open("a", encoding="utf-8") as f:
        f.write(f"{now()} | {phase} | {op['operationId']} | {op['stage']} | {op['target']['tag']}\n")
        f.flush()
        os.fsync(f.fileno())


class Pipeline:
    def __init__(self, cfg):
        self.cfg = cfg
        self.services = Services(cfg)
        self.stage = "Probe"
        self.changes = []
        self.op = None
        self.previous = None
        self.desired = dict(
            binding=cfg.binding,
            target=cfg.identity,
            runtime=cfg.runtime_id,
            ingress=self.services.nginx_id,
            listener=self.services.listener,
            files=self.services.fingerprints(),
            ports=self.services.ports(),
            restartProof=cfg.restart_proof,
            inventory=digest(canonical(cfg.inventory)),
        )
        self.fingerprint = digest(canonical(self.desired))
        self.schema = database.packaged_migrations(cfg.jar)
        self.db = None
        self.account_plan = None
        self.live = None
        self.started = time.monotonic()
        self.lap = self.started
        self.durations = {}
        self.plan = {}
        self.detail = {}
        self.running_target = None

    def report(self, status, **fields):
        current = self.op or self.previous or {}
        if not isinstance(current, dict):
            current = {}
        return dict(
            operationId=current.get("operationId"),
            deploymentId=self.cfg.id,
            targetVersion=self.cfg.identity["tag"],
            installedVersion=(self.previous or {}).get("target", {}).get("tag"),
            stage=self.stage,
            status=status,
            elapsedMs=round((time.monotonic() - self.started) * 1000),
            phaseMs=self.durations,
            operationPhaseMs=current.get("phaseMs", {}),
            sourceVersion=current.get("sourceVersion") or ((self.previous or {}).get("target", {}).get("tag") if self.op else None),
            runningVersion=(self.running_target or {}).get("tag"),
            runningCommit=(self.running_target or {}).get("commit"),
            databaseRunning=(self.db or {}).get("running"),
            databaseScope=self.cfg.scope,
            businessChecks=getattr(self.cfg,"checks",[]),
            authorizationSha256=current.get("inputSha256"),
            previousWorkers=current.get("standingBefore"),
            externalHosts=dict(action="preserve",versionEvidence="not_observed",
                verifiedManagers=current.get("verifiedManagers"),
                before=current.get("chatBefore"), verified=current.get("chatAfter")),
            evidenceSource="active_operation" if self.op else "last_installation" if current else "none",
            applications=self.cfg.apps,
            installedCommit=(self.previous or {}).get("target", {}).get("commit"),
            targetCommit=self.cfg.identity.get("commit"),
            targetPayload=self.cfg.identity.get("payload"),
            minimumRuntimeContract=(self.db or {}).get("minimumRuntimeContract"),
            incomplete=bool(self.op),
            sourceOperationId=current.get("source") if self.op else current.get("operationId"),
            installedVersionBinding=(self.previous or {}).get("installedVersionBinding"),
            recordedAt=current.get("completedAt", current.get("createdAt")),
            continuity=current.get("continuity"),
            standingWorkers=current.get("standingAfter", current.get("standingBefore")),
            pricesPoints=current.get("effectivePricesPoints"),
            acceptance=self.acceptance_report(current),
            **self.plan,
            **self.detail,
            completedChanges=current.get("changes", []),
            changes=self.changes,
            recoveryPoint=current.get("recoveryPoint"),
            traffic=self.traffic(),
            databaseRank=(self.db or {}).get("validatedRank"),
            **({"accountPreflight": self.account_plan} if self.account_plan is not None else {}),
            runtimePid=int(self.live["MainPID"]) if self.live else None,
            **fields,
        )

    @staticmethod
    def acceptance_report(current):
        state = current.get("memberJourney") or {}
        accepted = current.get("acceptance") or state.get("verified")
        selection = (current.get("inputs") or {}).get("acceptance", {})
        attempted = state.get("calls", {})
        requests = [dict(r, state=attempted.get(r["entrypoint"], {}).get("status", "not_sent"))
                    for r in selection.get("requests", [])]
        return dict(verified=bool(accepted), cleanup=state.get("cleanup"),
                    channel=selection.get("channel"), group=selection.get("group"), requests=requests,
                    inventory=(accepted or {}).get("inventory"),
                    calls=attempted, keyId=state.get("keyId"),
                    confirmedMessages=(accepted or {}).get("confirmedMessages"),
                    temporaryMember=selection.get("userId"),
                    remaining=state.get("remaining", []),
                    callIds=(accepted or {}).get("callIds", []))

    def traffic(self):
        if not self.cfg.tls:
            return "loopback"
        return "open" if self.services.gate.is_file() else "restricted"

    def save(self):
        self.op["changes"] = list(dict.fromkeys(self.op.get("changes",[]) + self.changes))
        atomic(self.cfg.op, self.op)

    def step(self, name):
        mark = time.monotonic()
        self.durations[self.stage] = self.durations.get(self.stage, 0) + round((mark - self.lap) * 1000)
        phases = self.op.setdefault("phaseMs", {})
        phases[self.stage] = phases.get(self.stage, 0) + round((mark - self.lap) * 1000)
        self.lap = mark
        self.stage = name
        self.op["stage"] = name
        self.op.pop("lastResult", None)
        self.save()

    def remember_failure(self, fields):
        # A detached client may never receive stdout. Retain only sanitized
        # contract fields for the next operator, never process output.
        if self.op and self.stage not in ("Probe", "Prepare"):
            self.op["lastResult"] = dict(**fields, at=now())
            self.save()
            audit(self.cfg, self.op, fields["code"])

    def probe(self, read_only=False):
        c, svc = self.cfg, self.services

        def record_at(path):
            if not path.exists() and not path.is_symlink():
                return None
            need(path.is_file() and not path.is_symlink(), "INVALID_RECORD", "Check the deployment records.")
            record = read_json(path)
            need(
                isinstance(record, dict)
                and record
                and isinstance(record.get("target"), dict)
                and isinstance(record.get("operationId"), str),
                "INVALID_RECORD",
                "Retain and reconcile the existing deployment record.",
            )
            return record

        self.previous = record_at(c.state)
        self.op = record_at(c.op)
        for record in (self.op, self.previous):
            if record:
                need(
                    record.get("binding") == c.binding,
                    "DEPLOYMENT_IDENTITY",
                    "Reconcile the installation, database, Redis scope and service identity.",
                )
        if self.op:
            need(
                self.op.get("fingerprint") == self.fingerprint,
                "UNFINISHED_DEPLOYMENT",
                "Re-run the original verified package and configuration first.",
            )
            need(
                self.op.get("kind") in ("install", "update", "takeover")
                and all(self.op.get(k) == v for k, v in self.desired.items())
                and self.op.get("operationId")
                and uuid.UUID(self.op["operationId"]).hex == self.op["operationId"]
                and type(self.op.get("restart")) is bool
                and type(self.op.get("reload")) is bool,
                "OPERATION_DRIFT",
                "Check the complete operation record and original target.",
            )
            if read_only:
                self.detail["unfinishedStage"] = self.op["stage"]
                active = service_state("xa-mass-deploy.service")["ActiveState"] == "active"
                self.detail["deployerActive"] = active
                if active:
                    # A running owner may be between stop, migration and start.
                    # Never diagnose a transient database/PID mismatch as drift.
                    self.stage = self.op["stage"]
                    return self.report(
                        "in_progress", code="DEPLOYMENT_RUNNING", ready=False, retryable=True,
                        nextAction="Wait for xa-mass-deploy.service, then read status. Do not start another deploy.",
                    )
        # Only an interrupted, stopped upgrade may finish an unconfirmed
        # Flyway suffix. Its source must still be the verified recovery point.
        self.resume_migration = bool(
            self.op and self.previous and self.op.get("kind") == "update"
            and self.op.get("stage") == "Database" and not self.op.get("startIntent")
            and self.op.get("previousProviderGroups") is not None
        )
        prior_database = None
        if self.resume_migration:
            point = c.home / "recovery" / self.op["operationId"]
            need(str(point) == self.op.get("recoveryPoint") and point.is_dir()
                 and self.op["previousProviderGroups"] == database.previous_provider_groups(c.runtime),
                 "RECOVERY_DRIFT", "Reconcile the stopped upgrade and original supplier groups.")
            prior_database = read_json(point / "postgresql" / "backup.json")
        self.db = database.inspect(c, prior_database)
        self.action = database.compare(self.db, self.schema, c.contract)
        if self.resume_migration and self.db and self.db["validatedRank"] < self.db["migration"]:
            need(self.action != "compatible", "SCHEMA_DRIFT", "Unexpected migration beyond this package.")
            self.action = "migrate"
        self.live = service_state(svc.name)
        web = service_state(svc.web) if c.tls else None
        active = self.live["ActiveState"] == "active"
        need(
            bool((self.db or {}).get("running")) == active,
            "PROCESS_DATABASE_MISMATCH",
            "Confirm the service PID and database owner before retrying.",
        )
        installed = None
        if c.release.exists():
            installed = package(c.release) if not c.release.is_symlink() else None
            need(
                installed == c.identity,
                "TARGET_CONFLICT",
                "The target release directory belongs to different bytes.",
            )
        if self.previous:
            need(
                isinstance(self.previous.get("target", {}).get("tag"), str)
                and re.fullmatch(r"v\d+\.\d+\.\d+", self.previous["target"]["tag"]),
                "INSTALLATION_DRIFT",
                "Reconcile the previous version.",
            )
            self.kind = "update"
            prior = self.previous
            old = c.home / "releases" / prior["target"]["tag"]
            need(
                self.db
                and c.current.is_symlink()
                and c.current.resolve() in ([old, c.release] if self.op else [old])
                and (installed if old == c.release else package(old)) == prior["target"],
                "INSTALLATION_DRIFT",
                "Check current, previous payload and PG binding.",
            )
            if self.op:
                need(
                    self.op.get("source") == prior["operationId"]
                    or prior["operationId"] == self.op["operationId"],
                    "OPERATION_DRIFT",
                    "Check the operation against the original installation.",
                )
            if not self.op:
                need(
                    read_json(c.receipt) == prior["target"],
                    "RECEIPT_DRIFT",
                    "Reconcile the installed release record.",
                )
            need(
                prior["files"].keys() == self.desired["files"].keys(),
                "CONFIGURATION_DRIFT",
                "Check installed service paths.",
            )
            for file, expected in prior["files"].items():
                need(
                    check_file(Path(file), expected)
                    or self.op
                    and file in self.desired["files"]
                    and check_file(Path(file), self.desired["files"][file]),
                    "CONFIGURATION_DRIFT",
                    "Reconcile changes outside deployment.yaml.",
                    actual=Path(file).name,
                )
        elif self.op:
            self.kind = self.op["kind"]
        else:
            self.kind = "takeover" if self.db else "install"
            need(
                not active
                and not self.live["FragmentPath"]
                and (not web or not web["FragmentPath"])
                and not c.current.exists()
                and not c.current.is_symlink()
                and not c.receipt.exists()
                and not (c.home / "releases").exists()
                and not svc.gate.exists()
                and not c.audit.exists()
                and not any(p.exists() or p.is_symlink() for p in svc.units),
                "UNMANAGED_INSTALLATION",
                "Reconcile the previous installation. Keep its recovery point and use clean managed paths.",
            )
            if self.db:
                need(
                    "import-manifest" in c.bootstrap and "confirmation" in c.bootstrap,
                    "UNPROVEN_TAKEOVER",
                    "Supply the reviewed, stopped import manifest and confirmation.",
                )
            else:
                need(
                    "import-manifest" not in c.bootstrap
                    and "confirmation" not in c.bootstrap
                    and not any(
                        any(
                            str(file) != c.bootstrap.get("administrator-seed")
                            and not file.is_relative_to(c.root)
                            for file in p.rglob(mask)
                        )
                        for p in (c.home, c.etc)
                        for mask in ("*.sqlite", "*.enc", "configuration.json", "users.json")
                    ),
                    "LEGACY_STORAGE",
                    "Complete the explicit offline migration before deploying.",
                )
        if self.op and (self.op.get("kind") in ("takeover", "update") or self.op.get("initialized")):
            need(self.db, "DATABASE_LOST", "Reconcile the original database. Never reseed it.")
        if active:
            need(
                not self.op
                or self.op.get("startIntent")
                or not (c.home / "recovery" / self.op["operationId"]).exists(),
                "RECOVERY_STALE",
                "The previous process is active again. Reconcile writes before using any recovery point.",
            )
            need(
                self.live["FragmentPath"] == str(svc.unit)
                and c.current.is_symlink()
                and match_runner(
                    self.live,
                    c.current.resolve(),
                    (c.identity if c.current.resolve() == c.release else self.previous["target"])["jar"],
                ),
                "RUNNING_JAR",
                "Check the systemd unit and the actual running JAR.",
            )
            self.running_target = c.identity if c.current.resolve() == c.release else self.previous["target"]
        if web and web["ActiveState"] == "active":
            need(web["FragmentPath"] == str(svc.webunit), "INGRESS_DRIFT", "Check the installed ingress unit.")
        prior = (self.previous or {}).get("ports", {})
        if self.op and self.op.get("startIntent"):
            prior = (
                {key: old + self.op["ports"][key] for key, old in prior.items()} if prior else self.op["ports"]
            )
        svc.check_ports(prior, active, web and web["ActiveState"] == "active")
        database.redis(c, not self.db)
        if not self.db:
            private(absolute(c.bootstrap["administrator-seed"]))
            if c.apps["batch-checks"]:
                need(
                    absolute(c.bootstrap["batch-seed"]).is_file(),
                    "BATCH_SEED",
                    "Supply the initial Batch Checks document.",
                )
        if self.kind == "takeover" and not active and not (self.op and self.op.get("importVerified")):
            database.takeover(c)
        self.same = bool(self.previous and self.previous["fingerprint"] == self.fingerprint)
        self.runtime_change = (
            not self.previous or self.previous["runtime"] != c.runtime_id or self.action == "migrate"
        )
        self.gateway_change = c.tls and (not self.previous or self.previous["ingress"] != svc.nginx_id)
        self.healthy = bool(
            active
            and self.same
            and not self.runtime_change
            and not self.op
            and ready(c.port)
            and self.live["NeedDaemonReload"] == "no"
            and (
                not web
                or web["ActiveState"] == "active"
                and web["NeedDaemonReload"] == "no"
                and svc.gate.is_file()
                and svc.public_status() == 200
            )
        )

    def prepare_reference(self):
        """Pin one catalog to this operation before restricting traffic. Never redownload on resume."""
        path = self.cfg.reference
        if path is None:
            return
        if "modelReference" not in self.op:
            if self.previous and self.previous["target"] == self.cfg.identity and self.previous.get("modelReference"):
                self.op["modelReference"] = self.previous["modelReference"]
            else:
                from xa_llm_reference import convert, download, render

                try:
                    doc = convert(download(), datetime.now(timezone.utc).date().isoformat())
                    data = render(doc)
                    need(len(data) <= 20_000_000, "REFERENCE_SIZE", "Check the model reference size.")
                except Exception as error:
                    raise Problem("REFERENCE_DOWNLOAD", "Check models.dev access and catalog format before retrying.") from error
                atomic(path, data, 0o644)
                self.op["modelReference"] = {"date": doc["date"], "sourceSha256": doc["sha256"], "sha256": digest(data)}
        self.check_reference(self.op)

    def check_reference(self, record):
        path = self.cfg.reference
        if path is not None:
            need(path.is_file() and not path.is_symlink()
                 and checksum(path) == record.get("modelReference", {}).get("sha256"),
                 "REFERENCE_DRIFT", "Restore the model reference pinned to this operation.")

    def prepare(self):
        c = self.cfg
        self.stage = "Prepare"
        if not self.healthy:
            required = sum(p.stat().st_size for p in c.root.rglob("*") if p.is_file())
            if self.previous and self.runtime_change:
                required += int(database.sql("SELECT pg_database_size(current_database())"))
            parent = next(p for p in [c.home, *c.home.parents] if p.is_dir())
            need(
                shutil.disk_usage(parent).free > required,
                "DISK_SPACE",
                "Free space for the installation and recovery point.",
            )
        if self.cfg.tls:
            self.services.validate_ingress()
        for target in (c.home, c.etc, c.evidence):
            need(
                target.resolve() == target
                and not target.is_relative_to(c.root)
                and not target.is_relative_to(c.home / "releases"),
                "UNSAFE_DESTINATION",
                "Keep release bytes and state in distinct absolute paths.",
            )

    def handoff(self):
        """Describe an existing operation without preparing fresh inputs or triggering a request."""
        c, op = self.cfg, self.op
        self.stage = op["stage"]
        self.plan["ready"] = False
        if op.get("lastResult"):
            return self.report(**op["lastResult"])
        state = op.get("memberJourney") or {}
        calls = state.get("calls", {})
        if not state.get("verified") and state.get("cleanup") == "done" and any(
            v["status"] == "failed" for v in calls.values()
        ):
            return self.report(
                "blocked",
                code="ACCEPTANCE_STOPPED",
                nextAction=(xa_llm_member.FAILED_CALL if xa_llm_member.can_confirm(state) else
                            "Inspect the original mismatched receipt. Do not replay."),
            )
        if any(v["status"] == "sent_or_unknown" for v in calls.values()):
            code = "RECONCILE_CALLS"
            hint = (
                "Resume this operation. The installer checks the original receipt before any remaining "
                "authorized call. Never replay a sent or uncertain request."
            )
        elif state.get("cleanup") == "pending" or state.get("verified") and state.get("cleanup") != "done":
            code = "RESUME_CLEANUP"
            hint = (
                "Resume the original operation to finish temporary member cleanup. Do not issue credentials."
            )
        else:
            code = "RESUME_DEPLOYMENT"
            hint = "Resume the original operation with this package and configuration. Reuse its saved decisions."
        self.plan["ready"] = True
        return self.report(
            "pending_acceptance" if self.stage in ("Verify", "Complete") else "prepared",
            code=code,
            retryable=True,
            nextAction=hint,
            nextCommand=[
                str(c.root / "xa-mass"),
                "deploy",
                "--version",
                c.identity["tag"],
                "--config",
                str(c.input_path),
            ],
        )

    def run(self, read_only=False, dry_run=False, *, accept_calls=None, details=False):
        c, svc = self.cfg, self.services
        running = self.probe(read_only)
        if running is not None:
            return running
        self.prepare()
        if ((dry_run or not read_only) and self.runtime_change and not self.resume_migration
                and not (self.op and self.op.get("startIntent"))):
            if self.action == "init" and c.contract >= 10:
                database.command(c, "plan-accounts", absolute(c.bootstrap["administrator-seed"]))
            elif self.action in ("verify", "compatible") and c.contract >= 10:
                self.account_plan = database.command(c, "plan-accounts", current_accounts=True)
            elif self.previous and self.action == "migrate" and (
                    "V17__unified_project_member.sql" in self.schema
                    or self.db["minimumRuntimeContract"] < 4 and "V10__account_permissions.sql" in self.schema):
                self.account_plan = database.command(c, "plan-accounts")
        if ((dry_run or not read_only) and self.action == "migrate" and self.previous
                and self.db["running"] and self.db["minimumRuntimeContract"] < 6
                and "V12__batch_credits.sql" in self.schema):
            database.command(c,"plan-points")
        if self.previous and self.same and not self.runtime_change and not self.op and self.live["ActiveState"] == "active":
            need(self.healthy, "INSTALLED_HEALTH", "Inspect the running service and ingress. No admission change.",
                 retryable=True)
        if self.healthy:
            self.check_reference(self.previous)
            self.stage = "Verify"
            # Diagnostics on an accepted service must never change admission.
            if not details:
                check_installed(svc, self.previous["acceptance"])
            if read_only and details:
                verify_login_providers(svc,existing=True)
                self.detail["observedWorkers"] = business.standing(svc, getattr(c, "standing", {}))
                observed = dict(self.previous)
                verify(svc, observed, self.previous["acceptance"])
                self.detail["observedChatWorkers"] = observed.get("chatAfter")
            self.stage = "Complete"
            return self.report("completed", code="NO_CHANGE")
        inputs = business.decisions(getattr(c, "inputs", None))
        policy = business.policies(c)
        reuse = self.same or bool(self.previous and not self.runtime_change
                                  and self.previous.get("inventory") == self.desired["inventory"])
        auto = bool(policy["member"] and not reuse)
        workers = {}
        chat = None
        grant = None
        batch = None
        if self.op:
            business.check_decisions(self.op, inputs, c)
            inputs = self.op.get("inputs")
            self.plan = dict(ready=True, requiredInputs=[], resume=True)
        elif dry_run or not read_only:
            if self.previous and self.action == "migrate" and self.db["minimumRuntimeContract"] < 6 and c.apps["batch-checks"]:
                batch = batch_checks_upgrade.snapshot()
            if auto and self.previous and self.db["running"] and self.db.get("validatedRank", 0) >= 10:
                _, _, _, grant = xa_llm_member.inspect_member(svc, xa_llm_probe.requests(c))
            self.plan = business.plan(c, self.previous, inputs, auto, batch, grant=grant)
            for needed, action in ((self.action == "migrate", "database_migration"),
                                   (self.runtime_change, "runtime_restart"), (self.gateway_change, "ingress_reload")):
                if needed:
                    self.plan["plannedChanges"].append(action)
            if self.previous and self.db["running"]:
                if grant:
                    def read(route, observation=None):
                        return api(svc, route.lstrip("/"), observation)

                    if "remote-supply" in c.checks or c.inventory:
                        chat = {}
                        xa_llm_probe.chat_workers(read, c, chat)
                        self.detail["observedChatWorkers"] = chat
                    if self.action == "migrate" and self.db["minimumRuntimeContract"] < 18:
                        self.detail["protocolUpgrade"] = xa_llm_probe.protocol_upgrade(
                            read, "managed-supply" in c.checks, chat or {}, c.text_dimensions
                        )
                workers = business.standing(svc, policy["workers"])
                self.detail["observedWorkers"] = workers
            need(read_only or self.plan["ready"], "DECISIONS_REQUIRED",
                 "Complete inputTemplate in a private JSON file. No service was stopped.")
        if accept_calls:
            if inputs and "acceptance" in inputs:
                state = (self.op or {}).get("memberJourney", {})
                need(xa_llm_member.can_confirm(state) and len(accept_calls) == 2,
                     "INPUT_CONFLICT", "Do not replace an outstanding or verified automatic call.")
            need(not read_only and self.op and self.op.get("activatedAt") and c.apps["llm"],
                 "CALL_SELECTION", "Run deploy without --accept-calls first. Confirm calls only for a pending activation.")
        if read_only:
            if self.op:
                return self.handoff()
            state = "prepared" if dry_run else "installed" if self.previous else "uninstalled"
            if not dry_run:
                hint = "Run deploy --dry-run from the verified target before starting a new operation."
            elif self.plan["ready"]:
                hint = "Run deploy with this version, configuration and any reviewed inputs."
            else:
                hint = "Review requiredInputs. Supply only the completed inputTemplate as a private --inputs file."
            return self.report(
                state,
                code="PLAN",
                kind=self.kind,
                databaseAction=self.action,
                runtimeChange=self.runtime_change,
                ingressChange=self.gateway_change,
                nextAction=hint,
            )
        for folder in (c.home, c.etc):
            directory(folder)
        directory(c.evidence, 0o700)
        if not self.op:
            prior_call = None
            if self.previous and self.db["running"] and c.apps.get("llm") and self.runtime_change:
                prior_call = xa_llm_probe.previous_call(svc, self.previous)
            self.op = {
                **self.desired,
                "priorCall": prior_call,
                "policy": policy,
                "standingBefore": workers,
                "chatBefore": chat,
                **({"memberGrant":grant} if grant else {}),
                "sourceVersion": (self.previous or {}).get("target",{}).get("tag"),
                **({"inputs": inputs, "inputSha256": digest(canonical(inputs))} if inputs else {}),
                **({"batchShape": batch_checks_upgrade.shape(batch)} if batch else {}),
                "kind": self.kind,
                "fingerprint": self.fingerprint,
                "operationId": uuid.uuid4().hex,
                "stage": "Prepare",
                "createdAt": now(),
                "source": (self.previous or {}).get("operationId"),
                "previousProviderGroups": (database.previous_provider_groups(c.runtime)
                                           if self.previous and self.action == "migrate" else None),
                "restart": self.runtime_change,
                "reload": self.gateway_change,
                "importVerified": self.kind == "takeover",
            }
            # A failed reference download must not lock out the offline configuration.
            self.prepare_reference()
            self.save()
            audit(c, self.op, "start")
        else:
            self.check_reference(self.op)
        op = self.op
        # A process killed after committing the deployment record only needs final reconciliation.
        if self.previous and self.previous["operationId"] == op["operationId"]:
            need(self.same and ready(c.port), "ACTIVATION_UNCERTAIN", "Reconcile the installed process.")
            verify_login_providers(svc)
            verify(svc, op, self.previous["acceptance"])
            return self.complete(self.previous["acceptance"])

        if not self.resume_migration:
            self.step("Drain")
        if c.tls:
            svc.restrict((self.previous or {}).get("listener"))
        if self.live["ActiveState"] == "active" and op["restart"] and not op.get("startIntent"):
            svc.stop()
            self.running_target = None
            self.live = service_state(svc.name)
            self.changes.append("runtime-stopped")
            self.db = database.inspect(c)
        if not op.get("startIntent"):
            if not self.resume_migration:
                self.step("Backup")
            if self.previous and op["restart"]:
                self.recovery()
                if self.action == "migrate" and not self.resume_migration:
                    batch_checks_upgrade.confirm_source(op)
            self.step("Database")
            if op["restart"]:
                self.db = database.initialize(c, self.action, op.get("previousProviderGroups"))
                if self.action in ("init", "migrate"):
                    self.changes.append(self.action)
            op["initialized"] = True
            self.step("Install")
            if not c.release.exists():
                self.changes.append("installed")
            install(c.root, c.release, c.identity)
            if c.current.resolve() != c.release:
                switch(c.home, c.release)
            self.step("Configure")
            svc.configure()
            op["startIntent"] = True
            self.save()
        need(
            c.current.resolve() == c.release
            and all(check_file(Path(path), h) for path, h in op["files"].items()),
            "INSTALLATION_DRIFT",
            "Inspect files before starting.",
        )
        self.step("Start")
        if service_state(svc.name)["ActiveState"] != "active":
            ctl("start", svc.name)
            self.changes.append("runtime-started")
        need(wait_for(lambda: ready(c.port), 90), "NOT_READY", "Inspect the Runtime journal.", status="failed")
        self.live = service_state(svc.name)
        need(match_runner(self.live, c.release, c.identity["jar"]), "RUNNING_JAR", "Verify running binary.")
        self.running_target = c.identity
        self.db = database.inspect(c)
        need(self.db and self.db["running"], "RUNTIME_OWNERSHIP", "Verify the deployment lock.")
        if not op.get("activatedAt"):
            op["activatedAt"] = datetime.now(timezone.utc).isoformat(timespec="milliseconds")
            self.save()
        svc.activate_ingress(op["reload"] and not op.get("ingressApplied"))
        op["ingressApplied"] = True
        self.step("Verify")
        verify_login_providers(svc)
        if "sourceDatabase" in op and "continuity" not in op:
            op["continuity"] = database.continuity(op["sourceDatabase"], self.db)
        batch_checks_upgrade.apply_prices(svc, op, self.save)
        if policy["workers"]:
            op["standingAfter"] = business.standing(svc, policy["workers"], op.get("standingBefore") or None, wait=True)
            self.save()
        options = dict(accept_calls=accept_calls)
        if inputs and inputs.get("acceptance"):
            options["journey"] = xa_llm_member.MemberJourney(svc, op, self.save)
        evidence = verify(svc, op, op.get("acceptance") or (self.previous["acceptance"] if reuse else None),
                          **options)
        op["acceptance"] = evidence
        if c.restart_proof and not evidence.get("restartVerified"):
            invocation = self.live.get("InvocationID")
            run_id = database.sql("SELECT run_id FROM platform.deployment WHERE singleton AND ready")
            need(invocation and run_id, "RUNNING_IDENTITY", "Check the live systemd and PostgreSQL owners.")
            run = digest(run_id.encode())
            first = evidence.setdefault("beforeRestart", dict(invocation=invocation, run=run))
            self.save()
            need(
                first["invocation"] != invocation and first["run"] != run,
                "RESTART_VERIFICATION_REQUIRED",
                f"Keep traffic restricted. Revoke the temporary key, restart {svc.name}, verify the fleet, then rerun deploy.",
                status="pending_acceptance",
                retryable=True,
            )
            evidence["restartVerified"] = True
        self.save()
        return self.complete(evidence)

    def complete(self, evidence):
        self.step("Complete")
        c = self.cfg
        record = {**self.op, "runtimePid": int(self.live["MainPID"]), "acceptance": evidence,
                  "completedAt": now(), "installedVersionBinding": dict(version=c.identity["tag"][1:],
                  gitCommit=c.identity.get("commit"),tag=c.identity["tag"],payload=c.identity.get("payload"))}
        atomic(c.receipt, c.identity)
        atomic(c.state, record)
        if c.tls:
            self.services.admission(True)
        audit(c, self.op, "done")
        c.op.unlink()
        sync_dir(c.etc)
        self.previous = record
        self.op = None
        return self.report("completed", code="ACCEPTED")

    def recovery(self):
        c, op, svc = self.cfg, self.op, self.services
        root = c.home / "recovery"
        directory(root, 0o700)
        target = root / op["operationId"]
        need(not self.db["running"], "DATABASE_BUSY", "Confirm old process exit.")
        cutover = (self.db["minimumRuntimeContract"] < 4 and "V10__account_permissions.sql" in self.schema
                   or self.db["minimumRuntimeContract"] < 6 and "V12__batch_credits.sql" in self.schema)
        if not target.exists():
            import tempfile

            with tempfile.TemporaryDirectory(dir=root) as temp:
                folder = Path(temp) / "data"
                folder.mkdir(mode=0o700)
                archive = database.archive_state()
                need(
                    not archive["usageWriterOpen"],
                    "WRITER_UNCONFIRMED",
                    "Inspect Usage shutdown before migration.",
                )
                info = db.backup(folder / "postgresql")
                # The account cutover changes who can reuse a registration. Capture the
                # stopped deployment's bound scope together with its configuration.
                runtime_data = None
                if cutover:
                    database.command(c, "backup-scope", folder / "redis.scope")
                    runtime_data = checksum(folder / "redis.scope")
                files = {}
                sources = [c.state, c.receipt, *svc.units]
                if runtime_data or self.action == "migrate":
                    sources.append(c.runtime)
                for index, path in enumerate(dict.fromkeys(sources)):
                    if path.exists():
                        copy = folder / str(index)
                        shutil.copyfile(path, copy)
                        files[str(path)] = [copy.name, checksum(copy)]
                atomic(
                    folder / "recovery.json",
                    dict(
                        operationId=op["operationId"],
                        binding=c.binding,
                        source=self.previous["target"],
                        files=files,
                        database=info,
                        redisScope=c.scope,
                        redisScopeSha256=runtime_data,
                        archive=archive,
                        masterKeyVersion=1 if "master" in c.credentials else None,
                    ),
                )
                folder.rename(target)
                sync_dir(root)
            self.changes.append("backup")
        point = read_json(target / "recovery.json")
        pg = target / "postgresql"
        need(
            point["operationId"] == op["operationId"]
            and point["binding"] == c.binding
            and point["source"] == self.previous["target"]
            and point["redisScope"] == c.scope
            and (not cutover or (point.get("redisScopeSha256") and str(c.runtime) in point["files"]))
            and (not self.resume_migration or "V17__unified_project_member.sql" not in self.schema
                 or str(c.runtime) in point["files"] and check_file(c.runtime, point["files"][str(c.runtime)][1]))
            and (not point.get("redisScopeSha256") or check_file(target / "redis.scope", point["redisScopeSha256"]))
            and point["database"] == read_json(pg / "backup.json")
            and check_file(pg / "xa-mass.dump", point["database"]["sha256"])
            and all(check_file(target / name, h) for name, h in point["files"].values()),
            "RECOVERY_DRIFT",
            "Do not reuse an unverified recovery point.",
        )
        op["sourceDatabase"] = database.checkpoint(point["database"])
        op["recoveryPoint"] = str(target)
        self.save()
