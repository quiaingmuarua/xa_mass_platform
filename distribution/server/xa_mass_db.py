"""Deployment-side PostgreSQL 17 operations. Never pass a secret in process arguments."""
from contextlib import contextmanager
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile

DB_ENV = ("URL", "USERNAME", "PASSWORD_FILE", "DEPLOYMENT_ID", "ROOT_CERTIFICATE")


def runtime_environment():
    return {"XA_MASS_DATABASE_"+k: os.environ["XA_MASS_DATABASE_"+k] for k in DB_ENV
            if "XA_MASS_DATABASE_"+k in os.environ}


def identity():
    return {"deployment": os.environ["XA_MASS_DATABASE_DEPLOYMENT_ID"], "scope": os.environ["XA_MASS_REDIS_SCOPE"]}


@contextmanager
def native(values=None):
    if values is None:
        values = runtime_environment()
    address = re.fullmatch(r"jdbc:postgresql://([A-Za-z0-9.-]+)(?::([0-9]{1,5}))?/([A-Za-z0-9_-]+)",
                           values["XA_MASS_DATABASE_URL"])
    if not address:
        raise ValueError("Expected a single PostgreSQL host and database")
    host, port, database = address.groups()
    env = {k:v for k,v in os.environ.items() if not k.startswith("PG")}
    env.update(PGHOST=host, PGPORT=port or "5432", PGDATABASE=database,
               PGUSER=values["XA_MASS_DATABASE_USERNAME"], PGCONNECT_TIMEOUT="5")
    ca = values.get("XA_MASS_DATABASE_ROOT_CERTIFICATE")
    if ca:
        env.update(PGSSLMODE="verify-full", PGSSLROOTCERT=ca)
    elif host == "127.0.0.1":
        env["PGSSLMODE"] = "disable"
    else:
        raise ValueError("PostgreSQL requires a trusted server certificate")
    with tempfile.TemporaryDirectory() as folder:
        lines = Path(values["XA_MASS_DATABASE_PASSWORD_FILE"]).read_text().splitlines()
        if len(lines) != 1 or not lines[0]:
            raise ValueError("Expect one PostgreSQL password")
        secret = lines[0]
        password = Path(folder)/"pgpass"
        escaped = secret.replace("\\","\\\\").replace(":","\\:")
        password.write_text("*:*:*:*:"+escaped+"\n")
        password.chmod(0o600)
        env["PGPASSFILE"] = str(password)
        yield env


def query(env, sql):
    return subprocess.check_output(["psql","-XAtq","-v","ON_ERROR_STOP=1","-c",sql],
                                   env=env, text=True, timeout=15).strip()


def check(*, migrating_from=None):
    with native() as env:
        result = json.loads(query(env,"""
            SELECT json_build_object('deployment',deployment_id,'scope',redis_scope,'ready',ready,
                'version',current_setting('server_version_num')::integer,
                'running',run_id IS NOT NULL,
                'minimumRuntimeContract',minimum_runtime_contract,
                'validatedRank',validated_rank,
                'migration',(SELECT max(installed_rank) FROM platform.flyway_schema_history),
                'history',(SELECT json_agg(json_build_array(installed_rank,version,type,script,checksum,success)
                                            ORDER BY installed_rank) FROM platform.flyway_schema_history))
            FROM platform.deployment WHERE singleton
            """))
        confirmed = result["validatedRank"] == result["migration"] > 0
        if not confirmed and migrating_from:
            old = migrating_from
            added = result["history"][len(old["history"]):]
            # Only a committed, ordered migration may advance the minimum before validated_rank.
            floor = old["minimumRuntimeContract"]
            for row in added:
                if floor == 1 and row[1:4] == ["7", "SQL", "V7__group_channel_pricing.sql"]:
                    floor = 2
                elif floor == 2 and row[1:4] == ["8", "SQL", "V8__customer_agents.sql"]:
                    floor = 3
                elif floor == 3 and row[1:4] == ["10", "SQL", "V10__account_permissions.sql"]:
                    floor = 4
                elif floor == 4 and row[1:4] == ["11", "SQL", "V11__usd_credits.sql"]:
                    floor = 5
                elif floor == 5 and row[1:4] == ["12", "SQL", "V12__batch_credits.sql"]:
                    floor = 6
                elif floor == 6 and row[1:4] == ["13", "SQL", "V13__personal_key_controls.sql"]:
                    floor = 7
                elif floor == 7 and row[1:4] == ["14", "SQL", "V14__account_and_external_identities.sql"]:
                    floor = 8
                elif floor == 8 and row[1:4] == ["16", "SQL", "V16__seedance_video_tasks.sql"]:
                    floor = 9
                elif floor == 9 and row[1:4] == ["17", "SQL", "V17__unified_project_member.sql"]:
                    floor = 10
                elif floor == 10 and row[1:4] == ["18", "SQL", "V18__wallet_reconciliation.sql"]:
                    floor = 11
                elif floor == 11 and row[1:4] == ["19", "SQL", "V19__llm_usage_evidence.sql"]:
                    floor = 12
                elif floor == 12 and row[1:4] == ["20", "SQL", "V20__platform_service_points.sql"]:
                    floor = 13
                elif floor == 13 and row[1:4] == ["21", "SQL", "V21__video_settlement.sql"]:
                    floor = 14
                elif floor == 14 and row[1:4] == ["22", "SQL", "V22__llm_model_profiles.sql"]:
                    floor = 15
                elif floor == 15 and row[1:4] == ["23", "SQL", "V23__unify_model_access.sql"]:
                    floor = 16
                elif floor == 16 and row[1:4] == ["24", "SQL", "V24__llm_responses.sql"]:
                    floor = 17
                elif floor == 17 and row[1:4] == ["25", "SQL", "V25__llm_channel_protocols.sql"]:
                    floor = 18
            compatible = floor == result["minimumRuntimeContract"]
            confirmed = (
                not result["running"] and not old["running"] and old["ready"]
                and compatible and all(old[k] == result[k] for k in ("deployment", "scope"))
                and 0 < old["migration"] == old["validatedRank"] == result["validatedRank"] < result["migration"]
                and old["history"] and result["history"][:len(old["history"])] == old["history"]
                and all(row[2] == "SQL" for row in added)
            )
        if not (170000 <= result["version"] < 180000 and result["ready"]
                and all(result[k] == v for k, v in identity().items())
                and result["history"] and all(row[-1] is True for row in result["history"])
                and result["minimumRuntimeContract"] > 0
                and confirmed):
            raise ValueError("Deployment binding, schema or version mismatch")
        return result


def checksum(path):
    with path.open("rb") as src:
        digest = hashlib.sha256()
        for chunk in iter(lambda: src.read(1024*1024), b""):
            digest.update(chunk)
        return digest.hexdigest()


def backup(directory):
    state = check()
    directory.mkdir(mode=0o700,parents=True,exist_ok=False)
    dump = directory/"xa-mass.dump"
    with native() as env:
        subprocess.run(["pg_dump","-Fc","--role=xa_mass_owner","--file",dump],check=True,env=env)
        subprocess.run(["pg_restore","--list",dump],check=True,env=env,stdout=subprocess.DEVNULL)
    dump.chmod(0o600)
    if state != check():
        raise ValueError("Deployment or migration identity changed during backup")
    info = {**state,"sha256":checksum(dump)}
    (directory/"backup.json").write_text(json.dumps(info))
    return info


def runtime_jar():
    root = Path(__file__).resolve().parent.parent
    return root/json.loads((root/"manifest.json").read_text())["serverJar"]


def restore(directory, *, jar=None):
    dump = directory/"xa-mass.dump"
    info = json.loads((directory/"backup.json").read_text())
    if (info["sha256"] != checksum(dump) or any(info[k]!=v for k,v in identity().items())
            or not info.get("history") or info.get("validatedRank") != info.get("migration")):
        raise ValueError("Backup identity or digest mismatch")
    with native() as env:
        if query(env, "SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace "
                      "WHERE n.nspname NOT LIKE 'pg_%' AND n.nspname<>'information_schema'") != "0":
            raise ValueError("Restore requires an empty target database")
        subprocess.run(["pg_restore","--exit-on-error","--single-transaction","--role=xa_mass_owner",
                        "--no-owner","--dbname",env["PGDATABASE"],dump],check=True,env=env)
    restored = check()
    for key in ("deployment", "scope", "history", "migration", "validatedRank", "minimumRuntimeContract", "running"):
        if restored[key] != info.get(key):
            raise ValueError("Restored database differs from recovery point: " + key)
    if restored["version"] // 10000 != info["version"] // 10000:
        raise ValueError("PostgreSQL major version changed")
    subprocess.run(["java", "-jar", jar or runtime_jar(), "db", "verify-restore"],
                   check=True, timeout=90, stdout=subprocess.DEVNULL)
    return restored


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("action",choices=("check","backup","restore","init","migrate","plan-points","plan-accounts","backup-scope","restore-scope","verify","release",
                                          "inspect-source","plan-import","import","verify-import"))
    parser.add_argument("args",nargs="*")
    args = parser.parse_args()
    os.umask(0o077)
    if args.action in ("check","backup","restore"):
        fn = {"check":check,"backup":backup,"restore":restore}[args.action]
        print(json.dumps(fn(*map(Path,args.args))))
        return
    tools = Path(__file__).resolve().parent
    if args.action in ("inspect-source","plan-import","import","verify-import"):
        action = "verify" if args.action=="verify-import" else args.action
        cmd = ["java","-jar",tools/"xa-mass-import.jar",action,*args.args]
    else:
        cmd = ["java","-jar",runtime_jar(),"db",args.action,*args.args]
    subprocess.run(cmd,check=True)


if __name__ == "__main__":
    main()
