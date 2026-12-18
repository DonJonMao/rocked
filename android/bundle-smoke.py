#!/usr/bin/env python3
"""Check full coverage using a disposable directory and synthetic bytes."""
import contextlib
import io
import json
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import field


class BundleTest(unittest.TestCase):
    def test_every_payload_including_launcher_has_an_independent_digest(self):
        with tempfile.TemporaryDirectory() as root:
            fixture = Path(root) / "glass-app-debug.apk"
            fixture.write_bytes(b"synthetic test content")
            package = Path(root) / "candidate"
            package.mkdir()
            with patch.object(field, "private_dir", return_value=package), contextlib.redirect_stdout(io.StringIO()):
                field.package({"glass": (fixture, {"sha256": field.digest(fixture)})},
                              SimpleNamespace(variant="debug", out=None))
            manifest = package / "SHA256SUMS"
            expected = {f.relative_to(package).as_posix(): field.digest(f)
                        for f in package.rglob("*") if f.is_file() and f != manifest}
            lines = [line.split("  ", 1) for line in manifest.read_text().splitlines()]
            self.assertEqual(expected, {name: checksum for checksum, name in lines})
            self.assertEqual(len(expected), len(lines))
            self.assertIn(fixture.name, json.loads((package / "build.json").read_text()))


if __name__ == "__main__":
    unittest.main()
