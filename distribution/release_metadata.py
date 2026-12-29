"""The version consumed by builds, release tooling and the forward upgrade proof."""
from __future__ import annotations

import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def metadata(root: Path = ROOT) -> dict[str, str]:
    return parse((root / "distribution/release.json").read_text(encoding="utf-8"))


def parse(text: str) -> dict[str, str]:
    data = json.loads(text)
    if not isinstance(data, dict) or set(data) != {"version", "upgradeFrom"}:
        raise ValueError("Expected version and upgradeFrom in distribution/release.json")
    version, source = data["version"], data["upgradeFrom"]
    if not isinstance(version, str) or not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version):
        raise ValueError("Expected a numeric major.minor.patch version")
    if not isinstance(source, str) or not re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+", source):
        raise ValueError("Expected a stable vMAJOR.MINOR.PATCH upgradeFrom tag")
    if tuple(map(int, source[1:].split("."))) >= tuple(map(int, version.split("."))):
        raise ValueError("upgradeFrom must precede the target release")
    return data


if __name__ == "__main__":
    print(metadata()["version"])
