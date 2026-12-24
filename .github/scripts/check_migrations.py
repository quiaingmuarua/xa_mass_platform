"""Check committed migrations against the merge base and stage added SQL for Squawk."""
from pathlib import Path
import re
import subprocess
import sys


ROOT = "server_jvm/src/main/resources/db/migration"


def scripts(ref):
    result = {}
    listing = subprocess.check_output(["git", "ls-tree", "-r", ref, "--", ROOT], text=True)
    for line in listing.splitlines():
        mode, kind, oid, path = line.split(maxsplit=3)
        match = re.fullmatch(ROOT + r"/V([1-9][0-9]*)__([a-z0-9_]+)\.sql", path)
        if not match or mode != "100644" or kind != "blob":
            raise SystemExit(f"Expected regular versioned SQL migration: {path}")
        number = int(match[1])
        if number in result:
            raise SystemExit(f"Duplicate migration V{number}")
        result[number] = (path, oid)
    return result


def check(previous, current, destination):
    for number, original in previous.items():
        if current.get(number) != original:
            raise SystemExit(f"Existing migrations are immutable: {original[0]}")
    for number in sorted(current.keys() - previous.keys()):
        if number <= max(previous, default=0):
            raise SystemExit(f"Out-of-order migration V{number}")
        path, oid = current[number]
        mode = "bootstrap" if not previous and number <= 4 else "incremental"
        folder = destination / mode
        folder.mkdir(parents=True, exist_ok=True)
        (folder / Path(path).name).write_bytes(subprocess.check_output(["git", "cat-file", "blob", oid]))
        print(f"Checking {mode} migration {path}")


if __name__ == "__main__":
    check(scripts(sys.argv[1]), scripts("HEAD"), Path(sys.argv[2]))
