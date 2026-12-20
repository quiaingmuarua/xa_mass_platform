"""Launch the performance CLI. Private stdin/stdout carry lifecycle requests only."""
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
from contextlib import ExitStack

from candidate_host import stop_process

ROOT = Path(__file__).resolve().parents[2]
LIB = Path(__file__).parent.resolve() / "java/build/install/xa-llm-performance/lib"


def main():
    os.umask(0o077)
    if not (LIB / "xa-llm-performance.jar").is_file():
        raise SystemExit("Run ./gradlew -p xa-llm/acceptance/java installPerformance")
    env = {k: v for k, v in os.environ.items() if k in (
        "PATH", "LANG", "JAVA_HOME", "HOME", "GITHUB_SHA", "GITHUB_RUN_ID",
        "GITHUB_RUN_ATTEMPT", "GITHUB_EVENT_NAME", "STATUS")}
    command = ["java", "-Xmx2g", "-XX:+ExitOnOutOfMemoryError", "-Djdk.virtualThreadScheduler.parallelism=16",
               "-cp", str(LIB / "*"), "com.xa.mass.llm.perf.Performance", *sys.argv[1:]]
    if sys.argv[1:2] in (["stage"], ["gate"], ["report"], ["plot"], ["--help"]):
        os.execvpe(command[0], command, env)
    if sys.platform != "linux":
        raise SystemExit("Measurements need Linux or WSL")
    from capacity.world import Environment

    def terminate(*_):
        raise KeyboardInterrupt

    signal.signal(signal.SIGTERM, terminate)
    with ExitStack() as stack:
        environment = Environment(stack, ROOT)
        with subprocess.Popen(command, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                              text=True, encoding="utf-8") as cli:
            try:
                for line in cli.stdout:
                    request = json.loads(line)
                    data = environment.handle(request)
                    cli.stdin.write(json.dumps(dict(sequence=request["sequence"], data=data)) + "\n")
                    cli.stdin.flush()
                code = cli.wait(timeout=10)
                if code == 0 and not environment.finished:
                    raise RuntimeError("Missing CLI cleanup acknowledgement")
                return code
            finally:
                stop_process(cli)


if __name__ == "__main__":
    sys.exit(main())
