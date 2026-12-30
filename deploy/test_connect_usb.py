"""Run from the repository root with python3 -B -m unittest deploy.test_connect_usb."""
from pathlib import Path
from types import SimpleNamespace
import tempfile
import unittest
from unittest.mock import patch
import zipfile

from deploy import connect_usb as usb


class ConnectionTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = Path(tmp.name)
        (root / "apk").mkdir()
        with zipfile.ZipFile(root / "apk/glass-app-debug.apk", "w") as apk:
            apk.writestr("classes.dex", "https://127.0.0.1:28443/api/inspection")
        self.args = SimpleNamespace(bundle=root, forward=28443, ca="fixture.crt", adb="mock-only",
                                    package="example.glass.usb", install=False, cert_sha256=None)
        self.path = None
        self.status = "Status: ok"
        self.calls = []
        for target, name in ((usb, "gateway"), (usb, "run"), (usb.subprocess, "run")):
            mock = patch.object(target, name)
            self.addCleanup(mock.stop)
            mock.start()
        usb.run.side_effect = self.adb
        usb.subprocess.run.return_value.returncode = 0

    def adb(self, tool, *args):
        self.assertEqual(tool, "mock-only")
        if args == ("-d", "get-serialno"):
            return "fixture"
        self.assertEqual(args[:2], ("-s", "fixture"))
        action = args[2:]
        self.calls.append(action)
        if action == ("reverse", "--list"):
            return f"UsbFfs tcp:28443 {self.path}" if self.path else ""
        if action == ("reverse", "--no-rebind", "tcp:28443", "tcp:28443"):
            self.assertIsNone(self.path)
            self.path = "tcp:28443"
        elif action == ("reverse", "--remove", "tcp:28443"):
            self.assertEqual(self.path, "tcp:28443")
            self.path = None
        elif action == ("shell", "am", "start", "-W", "-n",
                        "example.glass.usb/com.inspection.demo.glass.MainActivity"):
            return self.status
        else:
            self.fail(str(action))

    def test_requires_reuse_by_default(self):
        with patch("builtins.input", return_value=""):
            usb.connect(self.args)
        command = usb.subprocess.run.call_args.args[0]
        self.assertIn("--reuse-installed", command)
        self.assertNotIn("--install", command)
        self.assertIsNone(self.path)
        self.assertEqual(self.calls[-1], ("reverse", "--remove", "tcp:28443"))

    def test_install_is_explicit(self):
        self.args.install = True
        with patch("builtins.input", side_effect=KeyboardInterrupt), self.assertRaises(KeyboardInterrupt):
            usb.connect(self.args)
        self.assertIn("--install", usb.subprocess.run.call_args.args[0])
        self.assertIsNone(self.path)

    def test_wrong_configuration_or_bad_gateway_never_access_device(self):
        self.args.forward = 28444
        with self.assertRaises(RuntimeError):
            usb.connect(self.args)
        usb.gateway.assert_not_called()
        self.args.forward = 28443
        usb.gateway.side_effect = OSError
        with self.assertRaises(OSError):
            usb.connect(self.args)
        usb.run.assert_not_called()

    def test_existing_mapping_blocks_install(self):
        self.path = "tcp:1111"
        with self.assertRaises(RuntimeError):
            usb.connect(self.args)
        self.assertEqual(self.path, "tcp:1111")
        usb.subprocess.run.assert_not_called()

    def test_failed_verification_does_not_bind(self):
        usb.subprocess.run.return_value.returncode = 1
        with self.assertRaises(RuntimeError):
            usb.connect(self.args)
        self.assertEqual(self.calls, [("reverse", "--list")])

    def test_preserve_replaced_mapping(self):
        with patch("builtins.input", side_effect=lambda _: setattr(self, "path", "tcp:3030")):
            usb.connect(self.args)
        self.assertEqual(self.path, "tcp:3030")

    def test_failed_start_disconnects(self):
        self.status = "Error: activity missing"
        with self.assertRaises(RuntimeError):
            usb.connect(self.args)
        self.assertIsNone(self.path)
        self.assertEqual(self.calls[-1], ("reverse", "--remove", "tcp:28443"))
