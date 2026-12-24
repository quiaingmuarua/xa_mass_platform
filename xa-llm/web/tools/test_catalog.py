"""Offline conversion checks. Run via python -B -m unittest discover -s xa-llm/web/tools."""
import json
import unittest

import catalog


class SnapshotTest(unittest.TestCase):
    def source(self):
        def item(key):
            return dict(id=key, name="Local", modalities=dict(input=["text"], output=["text"]),
                        api="https://untrusted.example", npm="untrusted", env=["DONT_USE"], cost={"input": 1})
        models = {k + "/a": item(k + "/a") for k in [*catalog.LABS, "outside", "unused"]}
        providers = {key: {"models": {"abc": dict(item("abc"), canonical_model_id="outside/a"),
                                       "unknown": item("unknown")}} for key in catalog.SOURCES}
        return dict(providers=providers, models=models)

    def convert(self, data):
        return catalog.convert(json.dumps(data).encode(), "2026-12-22")

    def test_projection_and_stability(self):
        data = self.source()
        first = self.convert(data)
        self.assertIn("outside/a", first["models"])
        self.assertNotIn("unused/a", first["models"])
        self.assertEqual({"name": "Local"}, first["providers"]["google"]["unknown"])
        self.assertNotIn(b"untrusted", catalog.render(first))
        self.assertNotIn(b"DONT_USE", catalog.render(first))
        # Object order has no effect on the projected data. The source digest covers raw bytes.
        data["models"] = dict(reversed(list(data["models"].items())))
        reordered = self.convert(data)
        self.assertNotEqual(first["sha256"], reordered["sha256"])
        reordered["sha256"] = first["sha256"]
        self.assertEqual(catalog.render(first), catalog.render(reordered))
        self.assertEqual(first, catalog.decode(catalog.render(first)))

    def test_official_prices_only(self):
        data = self.source()
        for k in ("anthropic", "opencode-go"):
            row = data["providers"][k]["models"]["abc"]
            row.update(canonical_model_id="anthropic/a",cost={"input":1, "output":5, "cache_read":0,
                       "cache_write":1.25, "tiers":[{}]})
        offers = self.convert(data)["models"]["anthropic/a"]["prices"]
        self.assertEqual(1, len(offers))
        self.assertEqual("anthropic", offers[0]["provider"])
        self.assertEqual("0.000000", offers[0]["rates"]["cacheRead"])
        self.assertTrue(offers[0]["conditional"])

    def test_reject_corruption(self):
        for invalid in [b'{"a":1,"a":2}', b'{"models":', b'']:
            with self.assertRaises(ValueError):
                catalog.decode(invalid)
        for change in [dict(canonical_model_id="absent/id"), dict(id="other"), dict(name="x"*129)]:
            data = self.source()
            data["providers"]["google"]["models"]["abc"].update(change)
            with self.assertRaises(ValueError):
                self.convert(data)
        data = self.source()
        del data["models"]["outside/a"]["modalities"]
        with self.assertRaises(KeyError):
            self.convert(data)
        doc = self.convert(self.source())
        doc["models"]["outside/a"]["endpoint"] = "untrusted"
        with self.assertRaises(ValueError):
            catalog.validate(doc)

    def test_checked_in_snapshot(self):
        raw = catalog.OUTPUT.read_bytes().replace(b"\r\n", b"\n")
        actual = catalog.decode(raw)
        catalog.validate(actual)
        self.assertEqual(catalog.render(actual), raw)
