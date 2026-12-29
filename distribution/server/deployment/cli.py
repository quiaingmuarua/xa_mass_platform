import argparse
import fcntl
import json
import os
from pathlib import Path
import re
import shutil
import http.client
import subprocess
import tempfile

from .common import ENV, Problem, atomic, execute, need, package, read_json
from .config import Config
from .host import serve
from .pipeline import Pipeline

CODES = {
    "completed": 0,
    "prepared": 0,
    "installed": 0,
    "uninstalled": 0,
    "in_progress": 2,
    "pending_acceptance": 2,
    "blocked": 3,
    "failed": 4,
}
LOCK = "/run/lock/xa-mass-deploy.lock"


def handle(root, options):
    pipeline = None
    try:
        for binary in ("java", "systemctl", "psql", "redis-cli", "pg_dump", "pg_restore"):
            need(
                shutil.which(binary, path=ENV["PATH"]),
                "MISSING_DEPENDENCY",
                "Install " + binary + " before deployment.",
            )
        need(
            b'version "21.' in execute(["java", "-version"]).stderr,
            "JAVA_VERSION",
            "Select the Java 21 runtime.",
        )
        for binary in ("psql", "pg_dump", "pg_restore"):
            need(
                b" 17." in execute([binary, "--version"]).stdout,
                "CLIENT_VERSION",
                "Select PostgreSQL 17 client tools.",
            )
        identity = package(root, options.version)
        config = Config(root, identity, options.config)
        os.environ.clear()
        os.environ.update(config.env())
        config.inputs = getattr(options, "inputs", None)
        pipeline = Pipeline(config)
        return pipeline.run(options.dry_run or options.command == "status", options.dry_run,
                            accept_calls=options.accept_calls, details=getattr(options, "details", False))
    except Problem as error:
        fields = error.fields
    except (
        ValueError,
        TypeError,
        KeyError,
        IndexError,
        AttributeError,
        OSError,
        http.client.HTTPException,
        subprocess.SubprocessError,
    ) as error:
        fields = Problem(
            "INVALID_INPUT" if pipeline is None else "INSPECTION_FAILED",
            "Check the configuration, dependencies and service logs. Reconcile effects before rerunning.",
            actual=type(error).__name__,
        ).fields
    if pipeline:
        if not options.dry_run and options.command == "deploy":
            try:
                pipeline.remember_failure(fields)
            except OSError:
                fields["nextAction"] = "Check writable operation storage. " + fields["nextAction"]
        return pipeline.report(**fields)
    return dict(stage="Probe", targetVersion=options.version, **fields)


def show(result):
    result = (
        dict.fromkeys(
            (
                "deploymentId",
                "operationId",
                "stage",
                "targetVersion",
                "expected",
                "actual",
                "recoveryPoint",
                "nextAction",
            ),
            None,
        )
        | {"retryable": False, "changes": []}
        | result
    )
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return CODES[result["status"]]


def main(root, argv):
    os.umask(0o077)
    if len(argv) == 2 and argv[0] == "serve":
        serve(Path(argv[1]))
    parser = argparse.ArgumentParser(prog="xa-mass", allow_abbrev=False)
    sub = parser.add_subparsers(dest="command", required=True)
    parser.set_defaults(dry_run=False, version=None, accept_calls=None)
    bootstrap = sub.add_parser("admin-seed")
    bootstrap.add_argument("--output", type=Path, required=True)
    for name in ("deploy", "status"):
        p = sub.add_parser(name, allow_abbrev=False)
        p.add_argument("--config", type=Path, required=True)
        if name == "status":
            p.add_argument("--details", action="store_true", help="Recheck fleet and accepted history without writing.")
        if name == "deploy":
            p.add_argument("--version", required=True)
            p.add_argument("--dry-run", action="store_true")
            p.add_argument("--inputs", type=Path, help="Private JSON decisions scoped to this upgrade.")
            p.add_argument("--accept-calls", nargs="+", metavar="ID",
                           help="Confirm the proposed pair code or select Native and Playground Message IDs, in order.")
            p.add_argument("--internal-result", help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    try:
        if getattr(args, "inputs", None):
            args.inputs = args.inputs.absolute()
            need(not args.accept_calls, "INPUT_CONFLICT", "Use operation inputs or manual call confirmation.")
        if args.accept_calls:
            need(not args.dry_run and (
                len(args.accept_calls) == 1 and re.fullmatch(r"[0-9a-f]{16}", args.accept_calls[0])
                or len(args.accept_calls) == 2 and all(re.fullmatch(r"[a-zA-Z0-9_.:-]{1,128}", mid)
                                                       for mid in args.accept_calls)
            ), "CALL_SELECTION", "Use deploy --accept-calls CODE or --accept-calls NATIVE_ID PLAYGROUND_ID.")
        if args.command == "admin-seed":
            target = args.output.absolute()
            info = package(root)
            execute(["java", "-jar", root / info["jar"], "db", "admin-seed", target], code="SEED_NOT_CREATED")
            return show(dict(status="completed", stage="Prepare", code="ADMIN_SEED_CREATED"))
        args.config = args.config.resolve()
        need(os.geteuid() == 0, "OPERATOR", "Run as the deployment administrator on the target Linux host.")
        if args.command == "status" or args.dry_run:
            return show(handle(root, args))
        if args.internal_result:
            report = Path(args.internal_result)
            need(
                re.fullmatch(r"/run/xa-mass-job-[0-9]+-[a-z0-9_]+/result", str(report))
                and report.parent.stat().st_uid == 0
                and report.parent.stat().st_mode & 0o077 == 0,
                "RESULT_PATH",
                "Invoke the public deploy command.",
            )
            with open(LOCK, "a") as lock:
                try:
                    fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
                except BlockingIOError:
                    raise Problem("DEPLOYMENT_BUSY", "Inspect the existing deployment.", retryable=True)
                result = handle(root, args)
                if Path("/proc", report.parent.name.split("-")[3]).exists():
                    atomic(report, result)
                else:
                    # The CLI disconnected. State and audit remain in the installation.
                    report.parent.rmdir()
                return 0
        # No PTY or pipe to the service. An SSH disconnect must not kill the deployer.
        work = Path(tempfile.mkdtemp(prefix=f"xa-mass-job-{os.getpid()}-", dir="/run"))
        report = work / "result"
        namespace = []
        if not os.path.samefile("/proc/self/ns/net", "/proc/1/ns/net"):
            namespace = [f"--property=NetworkNamespacePath=/proc/{os.getpid()}/ns/net"]
        subprocess.run(
            [
                "systemd-run",
                *namespace,
                "--quiet",
                "--wait",
                "--collect",
                "--service-type=exec",
                "--unit=xa-mass-deploy.service",
                "--property=UMask=0077",
                "/usr/bin/python3",
                "-IB",
                root / "xa-mass",
                "deploy",
                "--config",
                args.config,
                "--version",
                args.version,
                *(["--accept-calls", *args.accept_calls] if args.accept_calls else []),
                *(["--inputs", str(args.inputs)] if args.inputs else []),
                "--internal-result",
                report,
            ],
            env=ENV,
            capture_output=True,
        )
        if not report.is_file():
            work.rmdir()
            state = execute(["systemctl", "is-active", "xa-mass-deploy.service"], check=False)
            if state.stdout.strip() in (b"active", b"activating"):
                busy = handle(
                    root,
                    argparse.Namespace(
                        version=args.version, config=args.config, command="status", dry_run=False, accept_calls=None
                    ),
                )
                return show(
                    dict(
                        **{
                            k: busy[k]
                            for k in ("stage", "operationId", "targetVersion", "deploymentId")
                            if k in busy
                        },
                        **Problem(
                            "DEPLOYMENT_BUSY", "Inspect the active deployment and wait.", retryable=True
                        ).fields,
                    )
                )
            raise Problem(
                "DEPLOYMENT_INTERRUPTED", "Inspect xa-mass-deploy.service and rerun the same command."
            )
        response = read_json(report)
        report.unlink()
        work.rmdir()
        return show(response)
    except Problem as error:
        return show(dict(stage="Probe", **error.fields))
    except (OSError, ValueError, KeyError):
        return show(
            dict(
                status="blocked",
                code="LAUNCH_FAILED",
                stage="Probe",
                nextAction="Check the target Release, systemd and operator access.",
            )
        )
