"""From one bootstrap administrator to the next day's first customer, in a private network."""

from argparse import ArgumentParser
from contextlib import ExitStack, suppress
from pathlib import Path
import tempfile

from operator_journey.browser import Workspace
from operator_journey.environment import installation
from operator_journey.evidence import Report
from operator_journey.operator import Journey


def exercise(args, report):
    with tempfile.TemporaryDirectory(prefix="operator-") as tmp, ExitStack() as stack:
        with report.stage("deployment"):
            env = stack.enter_context(installation(args, Path(tmp), report.data))
            ui = Workspace(stack, env[3])
            lab = Journey(stack, report, ui, *env)
            try:
                lab.empty()
            except Exception:
                with suppress(Exception):
                    ui.diagnostic(report)
                raise
        try:
            with report.stage("supply"):
                lab.first_supply()
            with report.stage("authorization"):
                lab.authorize()
            with report.stage("playground"):
                lab.order(lab.buyer)
            with report.stage("consumer"):
                lab.consumers()
            with report.stage("operator"):
                lab.expand()
            with report.stage("quota"):
                lab.quotas()
            with report.stage("fault"):
                lab.faults()
            with report.stage("recovery"):
                lab.restart()
            with report.stage("retirement"):
                lab.retire()
            with report.stage("reconciliation"):
                lab.reconcile()
                stack.close()
        except Exception:
            with suppress(Exception):
                ui.diagnostic(report)
            raise


def main():
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("--runtime-zip", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--expected-version")
    parser.add_argument("--expected-commit")
    args = parser.parse_args()
    report = Report(args.output)
    try:
        exercise(args, report)
    except Exception as error:
        report.finish(error)
        return 1
    return 0 if report.finish() else 1


if __name__ == "__main__":
    raise SystemExit(main())
