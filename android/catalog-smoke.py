#!/usr/bin/env python3
"""Exercise the private catalog command with synthetic mappings and no device access."""
from copy import deepcopy
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().with_name("build-catalog.py")


class CatalogTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.input = Path(self.directory.name) / "site.json"
        self.output = self.input.with_name("catalog.json")
        subprocess.run([sys.executable, SCRIPT, "--sample", self.input], check=True)
        self.sample = json.loads(self.input.read_text(encoding="utf-8"))

    def validate(self, data, valid):
        self.input.write_text(json.dumps(data), encoding="utf-8")
        result = subprocess.run([sys.executable, SCRIPT, "--mapping", self.input, "--output", self.output],
                                capture_output=True, text=True)
        self.assertEqual(valid, result.returncode == 0, result.stderr)
        self.assertNotIn("SAMPLE-001", result.stderr + result.stdout)
        self.assertEqual(self.output.exists(), valid)

    def test_demo(self):
        self.validate(self.sample, True)
        output = json.loads(self.output.read_text(encoding="utf-8"))
        self.assertTrue(output["demo"])
        self.assertEqual(output["assets"][0]["code"], "SAMPLE-001")
        self.assertEqual(output["assignees"], self.sample["assignees"])
        self.assertEqual(self.output.stat().st_mode & 0o077, 0)

    def test_example_cannot_claim_site(self):
        self.validate(dict(self.sample, demo=False), False)

    def test_missing_or_conflicting_identifiers_and_personnel(self):
        for change in (
            lambda d: d["assets"].pop(),
            lambda d: d["assets"][0].update(code="sample-002"),
            lambda d: d["assets"][0].update(templateId="chiller"),
            lambda d: d["assets"][0].update(name="错绑设备"),
            lambda d: d["assets"][0].update(code=""),
            lambda d: d["assets"][0].update(location=""),
            lambda d: d["assets"][0].update(id=d["assets"][1]["id"]),
            lambda d: d["assignees"].clear(),
            lambda d: d["assignees"][1].update(id=d["assignees"][0]["id"]),
            lambda d: d.update(demo="false"),
        ):
            data = deepcopy(self.sample)
            change(data)
            self.validate(data, False)

    def test_site_overlay_keeps_template_fields_and_asset_ids(self):
        data = self.sample
        data.update(demo=False, assignees=[{"id": "tester", "name": "合成人员"}])
        for i, row in enumerate(data["assets"]):
            row.update(code=f"TEST-{i:03}", location=f"合成场地 {i:03}")
        self.validate(data, True)
        output = json.loads(self.output.read_text(encoding="utf-8"))
        self.assertFalse(output["demo"])
        seed = json.loads((SCRIPT.parents[1] / "seed/building4-catalog.json").read_text(encoding="utf-8"))
        self.assertEqual([a["id"] for a in seed["assets"]], [a["id"] for a in output["assets"]])
        for base, result in zip(seed["templates"], output["templates"]):
            self.assertEqual(base["steps"][1:], result["steps"][1:])
            self.assertNotIn("演示编号", result["steps"][0]["instruction"])


if __name__ == "__main__":
    unittest.main()
