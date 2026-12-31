"""Batch Checks owns legacy point cutover and the effective-price probe."""

from decimal import Decimal
import json
import re

from deployment import database
from deployment.common import api, canonical, digest, need, pending


def check_price(value):
    need(
        isinstance(value, str)
        and re.fullmatch(r"(0|[1-9][0-9]{0,9})(\.[0-9]{1,6})?", value)
        and 0 < Decimal(value) <= Decimal("9007199254.740991"),
        "BATCH_PRICE",
        "Supply a positive point amount with at most six decimal places for each affected check.",
    )
    return format(Decimal(value).normalize(), "f")


def snapshot():
    raw = database.sql("SELECT document FROM batch_checks.configuration WHERE singleton")
    if not raw:
        return None
    return json.loads(raw)


def shape(config):
    # V12 intentionally renames and clears the price. Nothing else is authorized to change.
    data = dict(config)
    data["checks"] = {
        key: {k: v for k, v in check.items() if k not in ("unitPrice", "unitPricePoints")}
        for key, check in config["checks"].items()
    }
    return digest(canonical(data))


def price_input(batch):
    return dict(
        configurationSha256=digest(canonical(batch)), pricesPoints={k: None for k in sorted(batch["checks"])}
    )


def validate(decision, template):
    need(
        isinstance(decision, dict)
        and decision.keys() == template.keys()
        and decision["configurationSha256"] == template["configurationSha256"]
        and isinstance(decision["pricesPoints"], dict)
        and decision["pricesPoints"].keys() == template["pricesPoints"].keys(),
        "BATCH_PRICE_SCOPE",
        "Review the current configuration and every affected check.",
    )
    for value in decision["pricesPoints"].values():
        check_price(value)


def confirm_source(op):
    if "batchShape" in op:
        expected = op["inputs"]["batchChecks"]["configurationSha256"]
        need(
            digest(canonical(snapshot())) == expected,
            "BATCH_DRIFT",
            "Batch configuration changed after preflight. Keep the recovery point.",
        )


def apply_prices(svc, op, save):
    decision = (op.get("inputs") or {}).get("batchChecks")
    if not decision or op.get("priceFingerprint"):
        return
    path = "batch-checks/configuration"
    view = api(svc, path)
    saved = view["saved"]
    doc = saved["configuration"]
    prices = {k: check_price(v) for k, v in decision["pricesPoints"].items()}
    need(
        doc["checks"].keys() == prices.keys() and shape(doc) == op["batchShape"],
        "BATCH_DRIFT",
        "Batch configuration changed outside the authorized price update.",
    )
    intended = {
        **doc,
        "checks": {key: {**row, "unitPricePoints": prices[key]} for key, row in doc["checks"].items()},
    }
    if doc != intended:
        need(
            all(row.get("unitPricePoints") == "" for row in doc["checks"].values()),
            "BATCH_DRIFT",
            "Review existing prices before proceeding. No overwrite attempted.",
        )
        prior = op.setdefault("priceSource", saved["fingerprint"])
        need(prior == saved["fingerprint"], "BATCH_DRIFT", "Reconcile the previous save before retrying.")
        save()
        view = api(svc, path, dict(expectedFingerprint=prior, configuration=intended), method="PUT")
        saved = view["saved"]
    need(saved["configuration"] == intended, "BATCH_SAVE", "Saved prices differ from approved input.")
    if view["effective"]["fingerprint"] != saved["fingerprint"]:
        api(svc, path + ":activate", dict(expectedFingerprint=saved["fingerprint"]))
    # Verify reads the live configuration and catalog once, just before admission.
    op["priceFingerprint"] = saved["fingerprint"]
    save()


def check_catalog(view, catalog):
    saved, effective = view["saved"], view["effective"]
    actual = {c["checkId"]: c["unitPricePoints"] for c in catalog["checks"]}
    target = {k: v["unitPricePoints"] for k, v in saved["configuration"]["checks"].items()}
    need(
        target
        and saved["fingerprint"]
        and saved["fingerprint"] == effective["fingerprint"]
        and actual == target
        and len(actual) == len(catalog["checks"]),
        "BATCH_EFFECTIVE",
        "Reconcile saved settings, effective fingerprint and live check prices.",
        status="pending_acceptance",
        retryable=True,
    )
    return actual


def verify(read, activation, accepted):
    data = read("/batch-checks/configuration")
    prices = check_catalog(data, read("/batch-checks/catalog"))
    if (
        activation.get("priceFingerprint")
        and activation["priceFingerprint"] != data["effective"]["fingerprint"]
    ):
        pending("Applied Batch Checks prices changed before admission.")
    if not read("/projects/batch-checks"):
        pending("Check the Batch Checks Project.")
    if not accepted:
        activation["effectivePricesPoints"] = prices
