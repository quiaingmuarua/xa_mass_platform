"""One deployment-bound PG database. No automatic retries of uncertain writes."""

import io
import json
import os
from pathlib import Path
from urllib.parse import unquote, urlsplit
import zipfile
import zlib

import xa_mass_db as db
from .config import flag
from .common import ENV, Problem, absolute, atomic, canonical, digest, execute, need, private, read_json, secret


def redis(config, fresh):
    url = urlsplit(secret(config.redis))
    command = ["redis-cli", "--raw", "-h", url.hostname, "-p", str(url.port or 6379), "-n", url.path[1:] or "0"]
    env = ENV.copy()
    if url.password:
        env["REDISCLI_AUTH"] = unquote(url.password)
    if url.username:
        command += ["--user", unquote(url.username)]
    if url.scheme == "rediss":
        command += ["--tls", "--sni", url.hostname]

    def query(*args):
        return execute([*command, *args], env=env, timeout=8, code="REDIS_UNREACHABLE").stdout.strip()

    need(query("PING") == b"PONG", "REDIS_UNREACHABLE", "Check the Redis service and credentials.")
    if fresh:
        cursor = "0"
        for _ in range(10000):
            lines = query(
                "SCAN", cursor, "MATCH", "xa_mass:" + config.scope + ":*", "COUNT", "500"
            ).splitlines()
            need(
                len(lines) == 1 and lines[0].isdigit(),
                "REDIS_NOT_EMPTY",
                "Check the existing scope and use a reviewed takeover if appropriate.",
            )
            cursor = lines[0].decode()
            if cursor == "0":
                return
        raise Problem("REDIS_UNCONFIRMED", "Could not establish an unused scope in the scan budget.")


def sql(text, role="migrator", config=None):
    # Native libpq settings are constructed only from the selected login.
    with db.native(config.env(role) if config else None) as env:
        return db.query(env, text)


def inspect(config, prior_database=None):
    try:
        state = sql(
            """SELECT CASE WHEN current_setting('server_version_num')::int / 10000 <> 17 THEN 'wrong'
            WHEN to_regclass('platform.deployment') IS NOT NULL THEN 'initialized'
            WHEN EXISTS (SELECT FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
                WHERE n.nspname NOT LIKE 'pg_%' AND n.nspname<>'information_schema')
                OR EXISTS (SELECT FROM pg_namespace WHERE nspname NOT LIKE 'pg_%'
                           AND nspname NOT IN ('public','information_schema')) THEN 'partial'
            ELSE 'empty' END"""
        )
        need(
            state in ("empty", "initialized"),
            "DATABASE_UNRECOGNIZED",
            "Check PG 17 and incomplete or unrelated schemas. Do not reseed.",
            actual=state,
        )
        usable = sql(
            """SELECT NOT has_database_privilege(current_database(),'CREATE')
                       AND NOT has_schema_privilege('public','CREATE')""",
            "runtime",
            config,
        )
        need(usable == "t", "DATABASE_ROLE", "Use a restricted Runtime role without DDL privileges.")
        if state == "empty":
            return None
        data = db.check(migrating_from=prior_database)
        live = (
            sql(
                """SELECT EXISTS(SELECT FROM pg_locks WHERE locktype='advisory' AND granted
                    AND objid=1480674643 AND classid=0 AND objsubid=1
                    AND database=(SELECT oid FROM pg_database WHERE datname=current_database()))"""
            )
            == "t"
        )
        need(
            live == data["running"],
            "OWNERSHIP_UNCERTAIN",
            "Reconcile the previous Runtime and run marker. Never clear an active marker.",
        )
        need(
            sql("SELECT deployment_id FROM platform.deployment WHERE singleton", "runtime", config)
            == config.id,
            "DATABASE_ROLE",
            "Check Runtime grants and deployment identity.",
        )
        return data
    except Problem:
        raise
    except Exception:
        raise Problem(
            "DATABASE_UNVERIFIED", "Check database identity, scope, migration status, roles and connectivity."
        ) from None


def checkpoint(state):
    """Use the existing stopped backup manifest, without reading any business table."""
    return dict(deployment=state["deployment"], scope=state["scope"], rank=state["validatedRank"],
                count=len(state["history"]), historySha256=digest(canonical(state["history"])))


def continuity(source, current):
    need(source["deployment"] == current["deployment"] and source["scope"] == current["scope"]
         and current["validatedRank"] >= source["rank"]
         and digest(canonical(current["history"][:source["count"]])) == source["historySha256"],
         "DATABASE_DRIFT", "Compare the deployment, Redis scope and migration history with the recovery point.")
    return dict(databaseBinding="verified",sourceRank=source["rank"],targetRank=current["validatedRank"],
                migrationHistory="preserved")


def packaged_migrations(jar):
    # Flyway SQL checksum is CRC32 over UTF-8 lines, excluding their line terminators.
    with zipfile.ZipFile(jar) as outer:
        (library,) = [p for p in outer.namelist() if p.startswith("BOOT-INF/lib/xa-mass-server-jvm-")]
        with zipfile.ZipFile(io.BytesIO(outer.read(library))) as nested:
            result = {}
            for path in nested.namelist():
                if path.startswith("db/migration/V") and path.endswith(".sql"):
                    raw = nested.read(path).decode("utf-8-sig")
                    crc = zlib.crc32("".join(raw.splitlines()).encode())
                    result[Path(path).name] = crc if crc < 2**31 else crc - 2**32
    need(result, "MIGRATIONS_MISSING", "Use a complete Runtime ZIP.")
    return result


def compare(data, required, contract):
    if data is None:
        return "init"
    installed = {row[3]: row[4] for row in data["history"] if row[2] == "SQL"}
    order = sorted(required, key=lambda name: int(name.split("__")[0][1:]))
    count = min(len(order), len(installed))
    need(
        list(installed)[:count] == order[:count]
        and all(required[k] == installed[k] for k in required.keys() & installed.keys())
        and (required.keys() <= installed.keys() or installed.keys() <= required.keys()),
        "SCHEMA_DRIFT",
        "Reconcile migration names and checksums without repairing history.",
    )
    need(data["minimumRuntimeContract"] <= contract, "INCOMPATIBLE_RUNTIME", "Use a compatible Release.")
    if installed.keys() < required.keys():
        return "migrate"
    return "compatible" if installed.keys() > required.keys() else "verify"


def previous_provider_groups(runtime):
    """The verified prior installation writes canonical JSON to runtime.yaml."""
    try:
        mass = json.loads(runtime.read_bytes())["xa"]["mass"]
        section = mass.get("worker-provider", {})
        one, groups = section.get("group-id", ""), section.get("group-ids", [])
        if (not isinstance(one, str) or not isinstance(groups, list)
                or one and groups and groups != [one]):
            raise ValueError
        ids = [one] if one else groups
        if (len(ids) > 100 or len(set(ids)) != len(ids)
                or any(not isinstance(g, str) or not g for g in ids)):
            raise ValueError
        return sorted(ids)
    except (AttributeError, KeyError, TypeError, OSError, ValueError) as exc:
        raise Problem("SUPPLIER_SCOPE_UNKNOWN", "Reconcile the previous Runtime Provider groups.") from exc


def command(config, action, *args, previous_groups=None, current_accounts=False):
    env = config.env()
    initial_accounts = action == "plan-accounts" and bool(args)
    # An installed V17 directory needs only its database binding and the target settings.
    converting = action == "migrate" or (action == "plan-accounts" and not args and not current_accounts)
    if converting or action in ("plan-points", "backup-scope"):
        env["XA_MASS_REDIS_URL"] = secret(config.redis)
    if action in ("init", "migrate", "plan-accounts", "verify", "compatible") and config.contract >= 10:
        try:
            target = json.loads(config.settings)["xa"]["mass"]
            llm = target.get("scenarios", {}).get("llm", {})
            if config.contract >= 11:
                zone = llm.get("usage", {}).get("reporting-zone", "Asia/Shanghai")
                need(isinstance(zone, str) and bool(zone), "WALLET_ZONE", "Check the target Usage reporting zone.")
                env["XA_MASS_TARGET_USAGE_ZONE"] = zone
            enabled = flag(llm, "enabled") and flag(llm, "member-creation-enabled")
            env["XA_MASS_TARGET_MEMBER_CREATION_ENABLED"] = "true" if enabled else "false"
            env["XA_MASS_TARGET_MEMBER_GRANTS"] = target.get("users", {}).get("member-permission-grants-json", "{}")
            if converting:
                previous = json.loads(config.runtime.read_bytes())["xa"]["mass"].get("users", {})
                env["XA_MASS_PREVIOUS_ROLE_GRANTS"] = previous.get("role-permission-grants-json", "{}")
            need(isinstance(env.get("XA_MASS_PREVIOUS_ROLE_GRANTS", "{}"), str)
                 and isinstance(env["XA_MASS_TARGET_MEMBER_GRANTS"], str),
                 "MEMBER_GRANTS_FORMAT", "Use JSON strings for permission settings.")
        except (AttributeError, KeyError, TypeError, OSError, ValueError) as exc:
            raise Problem("MEMBER_SOURCE_UNKNOWN", "Verify the previous runtime.yaml and target member settings.") from exc
    if previous_groups is not None:
        env["XA_MASS_PREVIOUS_PROVIDER_GROUPS"] = json.dumps(previous_groups)
    result = execute(
        ["java", "-jar", config.jar, "db", action, *args],
        env=env,
        timeout=1800 if action == "backup-scope" else 180,
        code="DATABASE_" + action.upper(),
        check=action not in ("migrate", "plan-accounts","plan-points"),
    )
    if action == "plan-points":
        need(result.returncode==0, "POINT_CUTOVER_BLOCKED",
             "Check the saved Batch Checks configuration and bound Redis scope. Resolve pending approvals and unconfirmed point receipts with the previous Runtime.")
        return
    if initial_accounts:
        need(result.returncode == 0, "INITIAL_ACCOUNT_PREFLIGHT",
             "Check the empty database, initial administrator seed and named member IDs. "
             "XA LLM member creation requires chat.use in the member preset.")
        return
    if action == "plan-accounts":
        summary, conflicts = None, []
        for line in result.stdout.splitlines():
            if not line.startswith(b"{"):
                continue
            entry = json.loads(line)
            if not isinstance(entry, dict):
                continue
            if "accountTotals" in entry:
                summary = dict(counts=entry["accountTotals"], conflicts=entry["conflicts"])
            elif entry.get("to") == "SPLIT" or "missingOwner" in entry or "conflictingRole" in entry:
                conflicts.append({k: entry[k] for k in ("user", "from", "evidence", "missingOwner", "conflictingRole", "requiredMemberGrants") if k in entry})
        need(summary is not None and summary["conflicts"] == len(conflicts), "ACCOUNT_PREFLIGHT_UNAVAILABLE",
             "Verify the bound PG and Redis scope and permissions for the read-only account check.")
        need(not conflicts, "ACCOUNT_CONFLICT",
             "Review actual.accounts. Check the member preset against the target enrollment setting, "
             "reconcile named member grants and keep supplier identities separate before maintenance.",
             actual=dict(**summary, accounts=conflicts))
        need(result.returncode == 0, "ACCOUNT_PREFLIGHT_UNAVAILABLE", "Check the bound PG and Redis scope.")
        return summary
    if action == "migrate":
        # Keep the offline differences even for a blocked account cutover. Never
        # include SQL exceptions, process logs, registration keys or key material.
        rows = []
        for line in result.stdout.splitlines():
            if not line.startswith(b"{"):
                continue
            entry = json.loads(line)
            if isinstance(entry, dict) and {"user", "missingOwner", "conflictingRole"}.intersection(entry):
                rows.append(entry)
        if rows:
            point = config.home / "recovery" / read_json(config.op)["operationId"]
            atomic(point / "account-plan.json", rows)
        need(result.returncode == 0, "DATABASE_MIGRATE",
             "Review account-plan.json in the recovery point and reconcile any blocked accounts." if rows else
             "Review migration inputs and reconcile the original recovery point.", status="failed")


def takeover(config):
    seed = config.bootstrap
    source = absolute(seed["import-manifest"])
    env = config.env()
    env["XA_MASS_REDIS_URL"] = secret(config.redis)
    if "master" in config.credentials:
        env["XA_MASS_LLM_MASTER_KEY_FILE"] = str(config.credentials["master"])
    execute(
        ["java", "-jar", config.root / "tools/xa-mass-import.jar", "verify", source, seed["confirmation"]],
        env=env,
        timeout=1800,
        code="IMPORT_NOT_VERIFIED",
    )


def initialize(config, action, previous_groups=None):
    if action == "init":
        seeds = [private(absolute(config.bootstrap["administrator-seed"]))]
        if config.apps["batch-checks"]:
            seeds.append(absolute(config.bootstrap["batch-seed"]))
        command(config, action, *seeds)
    elif action == "migrate":
        command(config, action, previous_groups=previous_groups)
    command(config, "compatible" if action == "compatible" else "verify")
    result = inspect(config)
    need(result and not result["running"], "DATABASE_NOT_STOPPED", "Check exclusive ownership.")
    return result


def archive_state():
    return json.loads(
        sql(
            """SELECT json_build_object('pendingHistory',
            EXISTS(SELECT FROM history.task_history WHERE published_at IS NULL),
            'usageWriterOpen', EXISTS(SELECT FROM llm.storage_state WHERE running_since IS NOT NULL))"""
        )
    )
