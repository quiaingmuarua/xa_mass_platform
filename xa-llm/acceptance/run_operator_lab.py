"""Interactive Frontend Lab backed by the real Operator Journey environment (non-proof)."""

from argparse import ArgumentParser
from pathlib import Path
import signal
import tempfile
import time

from archives import require
from operator_journey.lab import STAGES, seed_stage, write_lab_state


def parse_args(argv=None):
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("--runtime-zip", type=Path, required=True)
    parser.add_argument("--state-dir", type=Path, required=True)
    parser.add_argument("--frontend-dist", type=Path)
    parser.add_argument("--until", choices=STAGES, default="authorization")
    parser.add_argument("--expected-version")
    parser.add_argument("--expected-commit")
    return parser.parse_args(argv)


def run_lab(args):
    from operator_journey.environment import installation

    stop = False

    def request_stop(_signum, _frame):
        nonlocal stop
        stop = True

    previous_int = signal.signal(signal.SIGINT, request_stop)
    previous_term = signal.signal(signal.SIGTERM, request_stop)
    finish_file = args.state_dir / "finish"
    if finish_file.exists():
        finish_file.unlink()

    proof = {"redis": {}, "interactive": True, "proof": False}
    try:
        with tempfile.TemporaryDirectory(prefix="operator-lab-") as tmp:
            with installation(args, Path(tmp), proof) as (api, run, witness, gate, sim, markers):
                seeded = seed_stage(args.until, api, run, witness, gate, sim, markers)
                manifest = write_lab_state(
                    args.state_dir,
                    stage=args.until,
                    run=run,
                    gate=gate,
                    sim=sim,
                    proof=proof,
                    seeded=seeded,
                    frontend_dist=args.frontend_dist,
                )
                print(
                    f"Lab ready (stage={args.until}, non-proof)\n"
                    f"  Login:     {run.url}/llm/login\n"
                    f"  Simulator: {sim.url}\n"
                    f"  Manifest:  {manifest}\n"
                    f"  Stop:      touch {finish_file}  (or Ctrl-C)",
                    flush=True,
                )
                try:
                    while not stop and not finish_file.exists():
                        require(run.process.poll() is None, "Runtime stopped")
                        time.sleep(1)
                except KeyboardInterrupt:
                    pass
    finally:
        signal.signal(signal.SIGINT, previous_int)
        signal.signal(signal.SIGTERM, previous_term)
    return 0


def main(argv=None):
    return run_lab(parse_args(argv))


if __name__ == "__main__":
    raise SystemExit(main())
