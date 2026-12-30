#!/usr/bin/env python3
"""Switch private settings without clean and check the produced APKs for stale values."""
import argparse
import os
from pathlib import Path
import secrets
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parent
MODULES = ("glass", "phone")


def inspect(module, expected, markers):
    directory = ROOT / (module + "-app") / "build"
    package = directory / f"outputs/apk/debug/{module}-app-debug.apk"
    with zipfile.ZipFile(package) as apk:
        code = [apk.read(name) for name in apk.namelist() if name.endswith(".dex")]
        assert not any(name.endswith("inspection_ca.crt") for name in apk.namelist())
    for key, marker in markers.items():
        present = any(marker.encode("ascii") in dex for dex in code)
        assert present == (key in expected), f"{module}: wrong APK contents for {key}"
    # A valid generated file alone is insufficient. An older cached Activity
    # could still carry an inlined URL or mode bit.
    javap = Path(os.environ["JAVA_HOME"]) / "bin/javap" if os.getenv("JAVA_HOME") else "javap"
    output = subprocess.check_output([javap, "-classpath", directory / "tmp/kotlin-classes/debug",
                                     "-c", "-p", f"com.inspection.demo.{module}.MainActivity"], text=True)
    fields = ("DIRECT_URL", "EMPLOYEE_COMPANION") if module == "glass" else ("REPORT_SYNC_URL", "EMPLOYEE_RELAY")
    for field in fields:
        assert f"/BuildConfig.{field}:" in output, f"{module}: missing runtime access to {field}"


def run():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--offline", action="store_true")
    options = parser.parse_args()
    nonce = secrets.token_hex(6)
    markers = {
        "first": f"https://a-{nonce}.example/api/inspection",
        "second": f"https://b-{nonce}.example/api/inspection",
        "reports": f"https://c-{nonce}.example/api/inspection/reports",
        "sample": f"synthetic-client-{nonce}",
    }
    # Private values live only in the temporary field config. Never connect to
    # these synthetic endpoints and never run adb or invoke the vendor SDK.
    profiles = [
        ("first", ["inspection.directUrl=" + markers["first"]], {"first"}, set()),
        ("second", ["inspection.directUrl=" + markers["second"]], {"second"}, set()),
        ("relay", ["inspection.employeeRelay=true", "inspection.syncUrl=" + markers["reports"],
                   "rokid.clientId=" + markers["sample"]], {"sample"}, {"reports", "sample"}),
        ("ordinary", [], set(), set()),
    ]
    with tempfile.TemporaryDirectory(prefix="glass-profiles-") as temp:
        settings = Path(temp) / "field.properties"
        for name, values, glass, phone in profiles:
            cmd = [ROOT / "gradlew", "--console=plain", "--max-workers=3"]
            if options.offline:
                cmd.append("--offline")
            if values:
                settings.write_text("\n".join(values) + "\n")
                cmd.append(f"-PfieldConfig={settings}")
            subprocess.run([*cmd, *[f":{module}-app:assembleDebug" for module in MODULES]], cwd=ROOT, check=True)
            inspect("glass", glass, markers)
            inspect("phone", phone, markers)
            print("PASS", name, "APK content and runtime configuration", flush=True)


if __name__ == "__main__":
    run()
