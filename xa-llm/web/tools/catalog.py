"""Refresh the reviewed models.dev reference or verify the shipped copy offline."""
import argparse
from datetime import date, datetime, timezone
import hashlib
import http.client
import json
from pathlib import Path
from decimal import Decimal
import re
import sys

ROOT = Path(__file__).resolve().parents[1] / "src/reference"
OUTPUT = ROOT / "models.catalog"
SOURCE = "https://models.dev/catalog.json"
LABS = "anthropic openai google deepseek moonshotai zhipuai alibaba minimax xai mistral".split()
SOURCES = "anthropic deepseek opencode-go github-copilot google".split()
MAX_BYTES = 20_000_000


def require(test, message):
    if not test:
        raise ValueError(message)


def unique(pairs):
    obj = dict(pairs)
    require(len(obj) == len(pairs), "Duplicate JSON key")
    return obj


def decode(raw):
    require(0 < len(raw) <= MAX_BYTES, "Invalid input size")
    return json.loads(raw.decode("utf-8"), object_pairs_hook=unique)


def download():
    client = http.client.HTTPSConnection("models.dev", timeout=20)
    try:
        client.request("GET", "/catalog.json", headers={"Accept": "application/json"})
        r = client.getresponse()
        require(r.status == 200 and r.headers.get_content_type() == "application/json", "Invalid source response")
        return r.read(MAX_BYTES + 1)
    finally:
        client.close()


def label(s, limit=128):
    require(isinstance(s, str) and 0 < len(s) <= limit and s.isprintable() and s.strip(), "Invalid label")
    return s.strip()


def chat(entry):
    modes = entry["modalities"]
    for name in ("input", "output"):
        require(isinstance(modes[name], list) and all(isinstance(m, str) for m in modes[name]), "Invalid modes")
    return "text" in modes["input"] and "text" in modes["output"]


def references(data):
    """Only the lab's direct offering, never an aggregator or a cheapest-price match."""
    found = {}
    for lab in LABS:
        for key, entry in data["providers"].get(lab, {}).get("models", {}).items():
            model = entry.get("canonical_model_id") or lab + "/" + key
            if not model.startswith(lab + "/") or model not in data["models"] or entry.get("id") != key:
                continue
            cost = entry.get("cost") or {}
            rates = {}
            for field, name in [("input", "input"), ("output", "output"), ("cache_read", "cacheRead"),
                                ("cache_write", "cacheWrite")]:
                v = cost.get(field)
                if type(v) in (int, float):
                    value = Decimal(str(v))
                    if value.is_finite() and 0 <= value < 10**12 and value.as_tuple().exponent >= -6:
                        rates[name] = format(value, ".6f")
            if "input" in rates and "output" in rates:
                found.setdefault(model, []).append(dict(provider=lab, upstream=label(key, 256), rates=rates,
                    conditional=bool(cost.keys() - {"input", "output", "cache_read", "cache_write"})
                                or lab in ("anthropic", "deepseek")))
    return {k: sorted(v, key=lambda r: r["upstream"]) for k, v in found.items()}


def validate(doc):
    require(set(doc) == {"format", "source", "date", "sha256", "labs", "models", "providers", "counts"}, "Format")
    require(doc["source"] == SOURCE and doc["format"] == 1 and doc["labs"] == LABS, "Unknown source or rules")
    require(re.fullmatch("[0-9a-f]{64}", doc["sha256"]), "Invalid digest")
    date.fromisoformat(doc["date"])
    models, providers = doc["models"], doc["providers"]
    require(set(providers) == set(SOURCES) and all(providers.values()), "Missing provider")
    require(doc["counts"] == counts(models, providers), "Inconsistent counts")
    require(set(LABS) <= {m.split("/")[0] for m in models}, "Missing lab")
    for key, m in models.items():
        require(re.fullmatch(r"[a-z0-9_-]{1,64}/.+", label(key, 256)), "Model without lab")
        label(m["name"])
        for field, v in m.items():
            if field in ("name", "family"):
                label(v)
            elif field == "prices":
                require(isinstance(v, list) and v, "Missing offers")
                for offer in v:
                    require(set(offer) == {"provider", "upstream", "rates", "conditional"}
                            and offer["provider"] == key.split("/")[0] and offer["provider"] in LABS
                            and isinstance(offer["conditional"], bool), "Invalid official source")
                    label(offer["upstream"], 256)
                    rates = offer["rates"]
                    require({"input", "output"} <= rates.keys() <= {"input", "output", "cacheRead", "cacheWrite"}
                            and all(re.fullmatch(r"(0|[1-9][0-9]{0,11})\.[0-9]{6}", p) for p in rates.values()),
                            "Invalid reference rates")
            elif field in ("context", "output"):
                require(type(v) is int and 0 <= v <= 2**53 - 1, "Invalid limit")
            elif field in ("tools", "reasoning", "images"):
                require(isinstance(v, bool), "Invalid capability")
            elif field in ("released", "updated"):
                date.fromisoformat(v + ("-01" if len(v) == 7 else ""))
            else:
                raise ValueError("Unexpected reference field")
    for items in providers.values():
        for key, item in items.items():
            label(key, 256)
            label(item["name"])
            require(set(item) <= {"canonical", "name"}, "Unexpected provider field")
            require("canonical" not in item or item["canonical"] in models, "Missing standard model")


def counts(models, providers):
    return dict(models=len(models), providers={k: len(v) for k, v in providers.items()})


def convert(raw, stamp):
    data = decode(raw)
    prices = references(data)
    providers, extra, models = {}, set(), {}
    for p in SOURCES:
        entries = providers[p] = {}
        for key, m in data["providers"][p]["models"].items():
            require(key == m["id"], "Upstream ID mismatch")
            if not chat(m):
                continue
            item = entries[key] = {"name": label(m["name"])}
            ref = m.get("canonical_model_id")
            if ref is not None:
                require(ref in data["models"], "Broken canonical reference")
                if chat(data["models"][ref]):
                    item["canonical"] = ref
                    extra.add(ref)
    for key, m in data["models"].items():
        if key not in extra and (key.partition("/")[0] not in LABS or not chat(m)):
            continue
        require(key == m["id"], "Standard ID mismatch")
        limits = m.get("limit", {})
        fields = dict(name=label(m["name"]), prices=prices.get(key), family=m.get("family"), context=limits.get("context"),
                      output=limits.get("output"), images="image" in m["modalities"]["input"],
                      tools=m.get("tool_call"), reasoning=m.get("reasoning"),
                      released=m.get("release_date"), updated=m.get("last_updated"))
        models[key] = {k: v for k, v in fields.items() if v is not None}
    doc = dict(format=1, source=SOURCE, date=stamp, sha256=hashlib.sha256(raw).hexdigest(),
               labs=LABS, models=models, providers=providers, counts=counts(models, providers))
    validate(doc)
    return doc


def render(doc):
    # Keep one sorted record per line so snapshot reviews highlight actual changes.
    def encode(x):
        return json.dumps(x, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False)

    def rows(obj):
        return "{\n" + ",\n".join(encode(k) + ":" + encode(obj[k]) for k in sorted(obj)) + "\n}"

    parts = [encode(k) + ":" + encode(doc[k]) for k in sorted(doc) if k not in ("models", "providers")]
    parts.append('"models":' + rows(doc["models"]))
    parts.append('"providers":{\n' + ",\n".join(encode(k) + ":" + rows(v) for k, v in sorted(doc["providers"].items())) + "\n}")
    return ("{\n" + ",\n".join(parts) + "\n}\n").encode()


def report(old, doc):
    for name, before, after in [("models", old.get("models", {}), doc["models"])] + [
        (k, old.get("providers", {}).get(k, {}), v) for k, v in doc["providers"].items()
    ]:
        print(name, "added", len(after.keys() - before.keys()), "removed", len(before.keys() - after.keys()))
        for key in sorted(before):
            if key not in after:
                print("removed", name, key)
            elif before[key] != after[key]:
                print("changed", name, key, before[key].get("canonical"), "->", after[key].get("canonical"))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["update", "check"])
    parser.add_argument("--input", type=Path, help="Local catalog.json for an offline update or comparison")
    parser.add_argument("--date", type=date.fromisoformat, help="Acquisition date for a local input")
    args = parser.parse_args()
    if args.action == "check":
        raw = OUTPUT.read_bytes()
        doc = decode(raw)
        validate(doc)
        require(raw.replace(b"\r\n", b"\n") == render(doc), "Unstable snapshot order")
        if args.input:
            require(convert(args.input.read_bytes(), doc["date"]) == doc, "Source differs")
    else:
        if args.input:
            require(args.input.stat().st_size <= MAX_BYTES, "Input too large")
        raw = args.input.read_bytes() if args.input else download()
        doc = convert(raw, str(args.date or datetime.now(timezone.utc).date()))
        report(decode(OUTPUT.read_bytes()) if OUTPUT.exists() else {}, doc)
        candidate = OUTPUT.with_suffix(".candidate")
        candidate.write_bytes(render(doc))
        candidate.replace(OUTPUT)
    print(doc["date"], doc["sha256"], doc["counts"])


if __name__ == "__main__":
    try:
        main()
    except (ValueError, KeyError, TypeError, AttributeError, OSError, http.client.HTTPException) as error:
        sys.exit(f"Catalog failed: {error}")
